package io.gewu.platform.worker.host;

import io.gewu.examples.fields.DataInput;
import io.gewu.examples.fields.FrozenAssets;
import io.gewu.examples.members.Samples;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.publication.PublicationPolicy.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.fields.Samples.*;
import static io.gewu.examples.members.Samples.time;
import static io.gewu.platform.contracts.ValueType.Primitive.FLOAT64;
import static io.gewu.platform.worker.host.FieldPipelineFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 测试代管资源授权、规则间订阅和时钟。只加载本机本次构建的算子，不接收外部包路径。 */
public final class PumpOperators implements AutoCloseable {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  static final String FIELD = "field-calculation", MEMBER = "member-aggregation";
  final PassiveOperatorLoader.OwnedPreparation owner;
  final Map<String, Plugin> plugins = new HashMap<>();
  public final Map<String, Object> evidence = new TreeMap<>();
  final DataStreamContract stream;
  final JsonNode scope;
  ResolvedNode dashboardSource;

  public PumpOperators(String mode, JsonNode scope) throws Exception {
    assertTrue(Set.of("local", "hybrid").contains(mode));
    this.scope = scope;
    // 代理联验沿用本轮控制服务回读的物理来源，固定响应回归仍使用原样本。
    var contract = new DataStreamJsonCodec();
    var sample = contract.readStream(Files.readString(Path.of(
        "contract-json/src/test/resources/source-catalog/v1", mode, "stream.json")));
    stream = scope.has("registeredStream") ? contract.readStream(scope.get("registeredStream").toString()) : sample;
    assertEquals(sample.fields(), stream.fields());
    assertEquals(sample.ref().parserRevision(), stream.ref().parserRevision());
    evidence.put("stream", stream.ref());
    owner = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory("pump-operators-"));
  }

  public void close() throws Exception { owner.close(); }

  record Plugin(Manifest manifest, OperatorFactory factory, PackageDigest digest) {}
  record Node(ResolvedNode plan, OperatorExecutionContext context, Operator operator) {}

  Plugin plugin(String module, String name) throws Exception {
    if (plugins.containsKey(name)) return plugins.get(name);
    var path = Path.of("operator-examples", module, "target",
        module.equals("result-output") ? "result-output.zip" : "packages/" + name + "-2.0.0.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    if (!module.equals("result-output"))
      assertEquals(Files.readString(Path.of(path + ".digest")).trim(), digest.value());
    try (var zip = new ZipFile(path.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
      var plugin = new Plugin(manifest, factory, digest);
      plugins.put(name, plugin);
      evidence.put(manifest.packageId(), digest.value());
      return plugin;
    }
  }

  Node open(Partition part, Plugin plugin, String node, String raw, InputContracts input,
            ResourceSnapshot resource) throws Exception {
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var resources = Map.of(resource.resourceId(), resource);
    var binding = new ResolveContext.Binding(plugin.digest(), plugin.manifest().operatorType(), config.fingerprint());
    var ctx = new ResolveContext(id(node), REV, resources, CAPS, binding);
    var factory = plugin.factory();
    var loader = factory.getClass().getClassLoader();
    try (var invocation = new PluginInvocationScope(loader)) {
      var plan = ((OperatorPlanner) factory).resolve(ctx, new ConfigView(config.value()), input);
      assertTrue(plan.diagnostics().isEmpty(), plan.diagnostics().toString());
      var context = new OperatorExecutionContext(part.runScope(), plan, resources);
      var operator = factory.create(plan, context);
      PassiveOperatorLoader.holdPlugin(operator::close, loader, owner);
      operator.open();
      return new Node(plan, context, operator);
    }
  }

  Loaded load(Partition part, String module, String name, String node, String example,
              InputContracts input, ResourceSnapshot resource) throws Exception {
    var config = JSON.readTree(Files.readString(Path.of("operator-examples", module, "package/examples.json")));
    var plugin = plugin(module, name);
    var loaded = open(part, plugin, node, config.get(example).toString(), input, resource);
    var contracts = new HashMap<String, EventContract>();
    input.byPort().forEach((key, edge) -> contracts.put(key, edge.get(0).contract()));
    return new Loaded(loaded.plan(), plugin.manifest(), loaded.context(),
        (SamplingGroupOperator) loaded.operator(), contracts);
  }

  // 每个业务对象独占输出授权和状态。点逐次发布，HTTP 只在五秒周期发布。
  final class Sink {
    final Partition part;
    final ResolvedNode source;
    final OutputBranches branches;
    final Map<Identity, State> states = new TreeMap<>(Comparator.comparing(Identity::value));

    Sink(Partition part, ResolvedNode source, String object, String field, String... targets) throws Exception {
      this.part = part;
      this.source = source;
      var inputs = edges(source, Map.of("result", "row"));
      var outputs = new ArrayList<OutputBranches.Branch>();
      boolean point = targets.length == 0;
      String kind = point ? "POINT" : "HTTP";
      String publish = point ? "\"EVERY_RESULT\"" : "\"PERIODIC\",\"periodMillis\":5000";
      for (String target : point ? new String[]{object + "." + field} : targets) {
        var resource = new ConfigurationJsonCodec().canonicalize("""
            {"spaceId":"%s","objectId":"%s","bindingRevision":"1","kind":"%s",
             "fields":{"%s":{"type":"FLOAT64","unit":"MPa"}}}
            """.formatted(part.spaceId().value(), object, kind, field));
        var binding = new ResourceSnapshot(id(target), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
            resource.fingerprint(), resource.value(), Set.of(point ? "point.write" : "result.publish"));
        var config = """
            {"sourceNode":"%s","sourcePort":"row","structure":"ROW","ruleVersion":"%s","target":"%s","kind":"%s",
             "bindingRevision":"1","publish":%s,"fields":[{"source":"%s","name":"%s","spec":{"type":"FLOAT64","unit":"MPa"}}]}
            """.formatted(source.nodeId().value(), part.version().value(), target, kind, publish, field, field);
        var sink = open(part, plugin("result-output", "result-output"), "out-" + target, config, inputs, binding);
        outputs.add(new OutputBranches.Branch(sink.plan(), binding, (ReceiptOutput) sink.operator()));
      }
      branches = new OutputBranches(part, inputs.byPort().get("result").get(0), outputs);
      for (var branch : outputs) {
        var key = branch.node().nodeId();
        states.put(key, branches.policy(key).initial());
      }
    }

    Step accept(int position, Trigger trigger, String raw, long now, OutputRecord row) {
      var result = new Result(part.spaceId(), part.runScope(), source.nodeId(), trigger, id("row"), 0);
      var downstream = new ArrayList<StageInput>();
      OutputBranches.Candidate candidate;
      if (row == null) {
        var decisions = new HashMap<Identity, Decision>();
        states.forEach((key, state) -> decisions.put(key, branches.policy(key).invalidate(state, result, time(now), now)));
        candidate = new OutputBranches.Candidate(decisions);
      } else {
        var event = new EventRecord(result.outputId(), row, Map.of());
        candidate = branches.accept(states, result, event, now);
        // 随均值点提交原行，回读后核对点值和事件身份，供下游按原契约验收。
        if (trigger.groupId().equals(id("GB20")) && !candidate.points().isEmpty())
          downstream.add(new StageInput(id("dashboard"), id("p0"), result.outputId(), bytes(EVENTS.encode(event))));
      }
      candidate.decisions().forEach((key, decision) -> states.put(key, decision.state()));
      assertTrue(candidate.deliveries().isEmpty());
      return new Step(position, Kind.INPUT, trigger, bytes(raw), candidate.changes(), candidate.points(),
          downstream, candidate.deliveries());
    }
  }

  static String bytes(String value) { return PartitionUpdate.encode(value.getBytes(UTF_8)); }
  static JsonNode point(Step step) {
    assertEquals(1, step.points().size());
    var update = step.points().get(0);
    assertEquals(id("1"), update.binding());
    var body = JSON.readTree(PartitionUpdate.decode(update.payload()));
    String object = body.get("objectId").asString();
    assertEquals(id(object + (object.startsWith("P") ? ".dp" : ".mean")), update.point());
    return body;
  }

  // 以浏览器实际保存的范围冻结 198 个角色。直报泵没有进出口绑定。
  MultiRoleSnapshot freeze() {
    var templates = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    for (var field : stream.fields()) {
      var code = field.pointCode();
      templates.put(code, new AssetBindingSnapshot.TemplatePoint(id("pump." + code.value()), code, FLOAT64, "MPa"));
    }
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var points = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    for (var item : scope.get("members")) {
      String pump = item.get("id").asString(), device = "D" + pump.substring(1);
      members.put(id(pump), new MultiRoleSnapshot.Member(id("pump"), Map.of()));
      var roles = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : stream.fields()) {
        String role = field.pointCode().value();
        var pair = item.get("points").get(roles.size());
        assertEquals(pump + "." + role, pair.get(0).asString());
        assertEquals("1", pair.get(1).asString());
        roles.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(stream.ref(),
            new AssetBindingSnapshot.Binding(id(device + "." + role), id(device), field.fieldPath(),
                id(pair.get(0).asString()), REV)));
      }
      points.put(id(pump), roles);
    }
    assertEquals(99, members.size());
    assertFalse(members.containsKey(id("P062")));
    return new AssetBindingSnapshotJsonCodec().freezeRoles(stream.ref().spaceId(), GROUP, REV,
        new MultiRoleSnapshot.Content(Set.of(stream), templates, Map.of(), members, points));
  }

  public Identity spaceId() { return stream.ref().spaceId(); }

  // 功率为独立的三泵受控输入。实际运行冻结属性算子，逐泵等权，不能按总功率相除。
  public void checkPower(Partition part) throws Exception {
    var frozen = snapshot(75);
    var input = load(part, FIELD, "asset-input", "source", "power-input",
        new InputContracts(Map.of()), resource(frozen));
    var arithmetic = load(part, FIELD, "field-arithmetic", "load", "load",
        edges(input.node(), Map.of("input", "power")), resource(frozen));
    assertEquals(Map.of(GROUP, frozen.ref().contentDigest()), arithmetic.node().fixedDependencies());
    var runner = arithmetic.runner();
    var loads = new ArrayList<Double>();
    var readings = List.of(60d, 50d, 24d);
    for (int i = 0; i < readings.size(); i++) {
      var group = sample(frozen, "P10" + (i+1), i, i * 1000L, Map.of("power", readings.get(i)));
      var result = calculate(runner, group, input.source(group).get(0).event().value());
      loads.add(((Float64Value) result.payload().field("load").value()).value());
    }
    assertEquals(List.of(80d, 50d, 80d), loads);
    double mean = loads.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    assertEquals(70d, mean);
    evidence.put("powerSample", Map.of("snapshot", frozen.ref(), "kW", readings, "percent", loads, "mean", mean));
  }

  public List<Step> produce(Partition part) throws Exception {
    var snapshot = freeze();
    var resource = FrozenAssets.project(snapshot, Set.of("readPoints"));
    var source = load(part, FIELD, "asset-input", "source", "asset-input", new InputContracts(Map.of()), resource);
    var joined = load(part, FIELD, "same-asset", "join", "same-asset", edges(source.node(), PRESSURE), resource);
    var calc = load(part, FIELD, "field-arithmetic", "calc", "field-arithmetic",
        edges(joined.node(), Map.of("input", "row")), resource);
    var join = joined.runner();
    var arithmetic = calc.runner();
    var states = new HashMap<String, SamplingGroupRunner.Snapshot>();
    var steps = new ArrayList<Step>();
    var pumps = new ArrayList<String>();
    pumps.add("P061");
    for (var member : scope.get("members")) {
      String pump = member.get("id").asString();
      if (!pump.equals("P061")) pumps.add(pump);
    }
    pumps.add("P061");
    var resolver = snapshot.resolver();
    var sinks = new HashMap<String, Sink>();
    for (String pump : pumps) {
      int pos = steps.size();
      long now = pos == 0 ? 0 : pos == 99 ? 16000 : 12000;
      double inlet = pos == 0 ? .50 : pos == 99 ? .80 : .40;
      var properties = Map.of(stream.fields().get(0).propertyName(), inlet, stream.fields().get(1).propertyName(), 1.20);
      var device = id("D" + pump.substring(1));
      String raw = JSON.writeValueAsString(Map.of("deviceId", device.value(), "timestamp", now, "properties", properties));
      var readings = new DataStreamJsonCodec().parse(stream, 0, pos, raw);
      var inputs = new ArrayList<InputEvent>();
      for (var reading : readings)
        inputs.add(DataInput.reading(resolver.resolve(reading).orElseThrow(), id("reading." + pos + "." + inputs.size())));
      var roles = Set.of(id("inlet"), id("outlet"));
      var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(stream.ref()), device),
          id(pump), SamplingEvent.Policy.PER_REPORT, roles);
      var report = new SamplingEvent.Report(readings.get(0).source(), device, now, roles, PackageDigest.ofBytes(raw.getBytes(UTF_8)));
      var event = rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
      var group = new SamplingGroup(id("source"), SamplingEventJsonCodec.sampleGroupId(event), event, inputs);
      var row = join.invoke(event, source.source(group), CLOCK, Optional.ofNullable(states.get(pump)));
      states.put(pump, row.state());
      var dp = calculate(arithmetic, group, row.outputs().get(0).value());
      if (!sinks.containsKey(pump)) sinks.put(pump, new Sink(part, calc.node(), pump, "dp"));
      var output = sinks.get(pump);
      var trigger = new Trigger(stream.ref().sourceInstanceId(), 0, pos, device, id(pump));
      var step = output.accept(pos, trigger, raw, now, dp);
      assertEquals(1.20 - inlet, point(step).at("/fields/dp").asDouble(), 1e-12);
      steps.add(step);
    }
    evidence.put("producers", new TreeSet<>(states.keySet()));
    return steps;
  }

  static long millis(JsonNode point) {
    var time = point.get("eventTime");
    return time.get("epochSeconds").asLong() * 1000 + time.get("nanoAdjustment").asLong() / 1_000_000;
  }

  record ReadingAt(String pump, long at, double dp, String source) {}

  ReadingAt direct() {
    var ref = stream.ref();
    var direct = new DataStreamContract(1, new StreamRef(ref.spaceId(), ref.sourceInstanceId(),
        id("pump-direct"), REV, ref.parserRevision()), List.of(new PointField("properties.delta", id("delta"), FLOAT64, "MPa")));
    String raw = """
        {"deviceId":"D062","timestamp":12000,"properties":{"delta":0.80}}
        """;
    var reading = new DataStreamJsonCodec().parse(direct, 0, 0, raw).get(0);
    evidence.put("direct", JSON.readTree(raw));
    return new ReadingAt("P062", reading.timestampMillis(), ((Float64Value) reading.value()).value(), raw);
  }

  // 成员关系及点转行使用分组包的测试契约。缺员时仅在先前有值的情况下撤回均值。
  final class Group {
    final Samples samples;
    final SamplingGroupRunner join, stats;
    final Sink sink;
    final String group;
    final int count;
    Optional<SamplingGroupRunner.Snapshot> state = Optional.empty();
    boolean available;

    Group(Partition part, String group, int first, int count) throws Exception {
      this.group = group;
      this.count = count;
      samples = new Samples(group, first, count);
      var relation = load(part, MEMBER, "relation-group", "join", "dp-group", samples.input("dp"), samples.resource);
      var result = load(part, MEMBER, "set-statistics", "stats", "dp-stats",
          edges(relation.node(), Map.of("members", "members")), samples.resource);
      join = relation.runner();
      stats = result.runner();
      if (group.equals("GB20")) dashboardSource = result.node();
      sink = new Sink(part, result.node(), group, "mean");
    }

    void update(List<Step> steps, ReadingAt reading, long now) {
      int pos = steps.size();
      var trigger = new Trigger(id("points"), 0, pos, id(reading.pump()), id(group));
      var sample = samples.sample(reading.pump(), "dp", now, reading.at(), reading.dp());
      var candidate = join.invoke(sample.sampling(), sample.inputs(), CLOCK, state);
      state = Optional.of(candidate.state());
      var set = candidate.outputs().get(0).value();
      var column = (ListValue) set.payload().field("dp").value();
      assertEquals(new Int32Value(count), set.payload().field("expectedCount").value());
      assertEquals(count, column.values().size());
      var statuses = new TreeMap<String, String>();
      for (var value : column.values()) {
        var member = (ObjectValue) value;
        statuses.put(((TextValue) member.field("member").value()).value(),
            ((TextValue) member.field("status").value()).value());
      }
      long valid = Collections.frequency(statuses.values(), "VALID");
      var event = new EventRecord(id("members." + pos), set, Map.of());
      if (group.equals("GB20") && valid == count && now < 15000) {
        evidence.put("members-" + pos, PackageDigest.ofBytes(EVENTS.encode(event).getBytes(UTF_8)).value());
      }
      var input = new InputEvent("members", event);
      var rows = stats.invoke(sample.sampling(), List.of(input), CLOCK, Optional.empty()).outputs();
      assertEquals(valid == count ? 1 : 0, rows.size());
      if (rows.isEmpty() && !available) {
        steps.add(new Step(pos, Kind.INPUT, trigger, bytes(reading.source()), List.of(), List.of(), List.of(), List.of()));
        return;
      }
      available = !rows.isEmpty();
      var step = sink.accept(pos, trigger, reading.source(), now, available ? rows.get(0).value() : null);
      var update = point(step);
      assertEquals(now, millis(update));
      assertEquals(available ? "VALUE" : "INVALIDATED", update.get("kind").asString());
      if (!available) {
        assertEquals(39, valid);
        assertEquals("EXPIRED", statuses.get("P061"));
        assertEquals("VALID", statuses.get("P062"));
        assertFalse(update.has("fields"));
      } else {
        double expected = group.equals("GA20") ? .80 : now < 15000 ? .7975 : .79;
        assertEquals(expected, update.at("/fields/mean").asDouble(), 1e-12);
      }
      var expired = statuses.entrySet().stream().filter(e -> e.getValue().equals("EXPIRED"))
          .map(Map.Entry::getKey).toList();
      evidence.put(group + "-" + now, Map.of("valid", valid, "expected", count,
          "expired", expired, "point", update));
      steps.add(step);
    }
  }

  public List<Step> aggregate(Partition part, List<Step> committed) throws Exception {
    assertEquals(100, committed.size());
    var a = new Group(part, "GA20", 1, 60);
    var b = new Group(part, "GB20", 61, 40);
    var steps = new ArrayList<Step>();
    var direct = direct();
    var updates = new HashSet<String>();
    for (var step : committed) {
      var body = point(step);
      assertTrue(updates.add(body.get("updateId").asString()));
      var pump = body.get("objectId").asString();
      assertNotEquals("P062", pump);
      var reading = new ReadingAt(pump, millis(body), body.at("/fields/dp").asDouble(), body.toString());
      if (reading.at() == 16000) {
        // 两次判定回调保留直报原时间，不增加直报更新数。
        b.update(steps, direct, 14999);
        b.update(steps, direct, 15000);
      }
      (pump.compareTo("P061") < 0 ? a : b).update(steps, reading, reading.at());
      if (pump.equals("P060")) b.update(steps, direct, direct.at());
      if (pump.equals("P061")) evidence.put(pump + "-" + reading.at(), body);
    }
    assertEquals(103, steps.size());
    return steps;
  }

  @FunctionalInterface public interface Commit {
    List<Step> append(List<Step> steps) throws Exception;
  }

  // 在独立包实例中重算已提交输入。候选只产生内存结果，没有分区写入器或目标客户端。
  public void compare(String mode, Partition live, List<Step> pressure, List<Step> means) throws Exception {
    var operation = "trial-" + UUID.randomUUID();
    var trial = new Partition(live.spaceId(), id(operation + "-run"), id("V4"), live.stageId(), live.partitionId());
    var pairs = new ArrayList<Map<String, Object>>();
    try (var isolated = new PumpOperators(mode, scope)) {
      var replay = isolated.aggregate(trial, pressure);
      assertEquals(means.size(), replay.size());
      for (int i = 0; i < means.size(); i++) {
        var digest = (String) evidence.get("members-" + i);
        if (digest == null) continue;
        assertEquals(digest, isolated.evidence.get("members-" + i));
        var actual = point(means.get(i));
        var candidate = point(replay.get(i));
        assertEquals(millis(actual), millis(candidate));
        assertEquals("GB20", candidate.get("objectId").asString());
        assertEquals(actual.get("fields"), candidate.get("fields"));
        assertNotEquals(actual.get("outputId"), candidate.get("outputId"));
        pairs.add(Map.of("position", String.valueOf(i), "inputDigest", digest, "ms", millis(actual),
            "value", actual.at("/fields/mean").asDouble(), "candidate", candidate.at("/fields/mean").asDouble()));
      }
    }
    assertEquals(List.of(12000L, 14999L), pairs.stream().map(p -> p.get("ms")).toList());
    evidence.put("comparison", Map.of("operationId", operation, "partition", trial,
        "pairs", pairs, "releaseState", "RELEASED"));
  }

  public void dashboard(Partition part, List<Step> committed, Commit commit) throws Exception {
    var sink = new Sink(part, Objects.requireNonNull(dashboardSource), "GB20", "mean", "A", "B");
    var times = new ArrayList<Long>();
    int position = 0;
    for (var step : committed) {
      if (step.points().isEmpty() || !step.points().get(0).point().equals(id("GB20.mean"))) continue;
      var body = point(step);
      long now = millis(body);
      times.add(now);
      OutputRecord row = null;
      if (body.get("kind").asString().equals("VALUE")) {
        var event = EVENTS.decode(new String(PartitionUpdate.decode(step.downstream().get(0).payload()), UTF_8));
        assertEquals(body.get("outputId").asString(), event.eventId().value());
        assertEquals(time(now), event.eventTime());
        assertEquals(new Float64Value(body.at("/fields/mean").asDouble()), event.payload().field("mean").value());
        row = event.value();
      } else {
        assertEquals("INVALIDATED", body.get("kind").asString());
        assertTrue(step.downstream().isEmpty());
      }
      var trigger = new Trigger(id("means"), 0, step.position(), id("GB20.mean"), id("GB20"));
      var input = sink.accept(position++, trigger, body.toString(), now, row);
      var saved = commit.append(List.of(input)).get(0);
      for (var change : saved.changes()) {
        var restored = sink.branches.policy(change.node()).restore(change);
        assertEquals(row == null ? Status.INVALIDATED : Status.BUFFERED, restored.status());
        sink.states.put(change.node(), restored);
      }

      // 只有已提交的撤回或恢复才允许进入定时轮次，18 秒观察时没有交付责任。
      if (now < 15000) continue;
      long tick = now == 15000 ? 15000 : 20000;
      var timers = new ArrayList<Step>();
      for (var key : sink.states.keySet()) {
        var policy = sink.branches.policy(key);
        var state = sink.states.get(key);
        if (tick == 20000) {
          assertEquals(time(16000), state.latest().eventTime());
          assertTrue(state.lastSent() < 0);
          evidence.put("waiting-18000", state.latest());
        }
        var decision = policy.tick(state, tick);
        assertEquals(tick == 15000 ? Status.NO_VALUE : Status.PUBLISHED, decision.status());
        assertEquals(tick == 15000 ? 0 : 1, decision.deliveries().size());
        evidence.put(key.value() + "-" + tick, decision.status());
        timers.add(new Step(position, Kind.TIMER, policy.timer(tick), bytes(Long.toString(tick)),
            decision.changes(), decision.points(), List.of(), decision.deliveries()));
      }
      for (var timer : commit.append(timers))
        for (var change : timer.changes())
          sink.states.put(change.node(), sink.branches.policy(change.node()).restore(change));
    }
    assertEquals(List.of(12000L, 14999L, 15000L, 16000L), times);
  }
}
