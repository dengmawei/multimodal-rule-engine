package io.gewu.platform.worker.host;

import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.publication.PublicationPolicy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.*;
import static io.gewu.examples.fields.Samples.*;
import static io.gewu.examples.fields.ArchiveTest.example;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 通过真实调度器和回环 Kafka 提交压差结果。仅回读已确认的点更新和交付责任。 */
class JointOutputIT extends FieldPipelineFixture {
  private static final Partition PART = new Partition(SPACE, id("field-run"), id("v1"), id("publish"), id("p0"));
  private static final Permit WRITER = new Permit(PART, 1, id("writer"));
  private static final Boundary START = new Boundary(PART, 0, 0, PackageDigest.ofBytes(new byte[0]));
  private static final Identity VERSION = id("joint-v1");
  private final List<String> evidence = new ArrayList<>();
  private final Map<Identity, PublicationPolicy.State> initial = new HashMap<>();
  private final Map<Long, SamplingGroup> groups = new LinkedHashMap<>();
  private Loaded source;
  private SamplingGroupRunner join;
  private SamplingGroupRunner calc;
  private OutputBranches outputs;

  private record State(Optional<SamplingGroupRunner.Snapshot> joined, Map<Identity, PublicationPolicy.State> policies) {}

  @Test void committedPressurePreservesEventTimeAcrossBatchSizes() throws Exception {
    source = load("source", "asset-input", example("asset-input"), new InputContracts(Map.of()));
    var joined = load("join", "same-asset", example("same-asset"), edges(source.node(), PRESSURE));
    var result = load("calc", "field-arithmetic", example("field-arithmetic"), edges(joined.node(), Map.of("input", "row")));
    join = joined.runner();
    calc = result.runner();
    for (var node : List.of(source, joined, result)) {
      evidence.add(node.manifest().packageId() + "=" + node.node().packageDigest().value());
    }
    prepareOutputs(result.node());
    var events = timeline();
    try (var broker = new SchedulerKafka()) {
      broker.start();
      var single = replay(broker, events, 1);
      var batched = replay(broker, events, 4);
      assertEquals(single, batched);
      verify(batched);
    }
    Files.write(Path.of("target/joint-evidence.txt"), evidence);
  }

  // 逐目标规划，所有目标绑定同一计算端口。配置和授权快照由测试提供。
  private void prepareOutputs(ResolvedNode calculation) throws Exception {
    var path = Path.of("../result-output/target/result-output.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    var profile = ValidationProfile.defaults();
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((SPACE.value() + " " + digest.value()).getBytes(UTF_8)));
    var check = new ValidationContext(id("output-check"), root, () -> false);
    var input = edges(calculation, Map.of("result", "row"));
    var branches = new ArrayList<OutputBranches.Branch>();
    var supplied = new PackageMaterial("result-output", () -> Files.newInputStream(path), digest);
    try (var material = new MaterialPreparer(profile).prepare(supplied, check);
         var zip = new ZipFile(path.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      assertEquals("gewu-result-output", manifest.packageId());
      validateEntry(profile, trust, material, check, digest);
      var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
      var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 100_000);
      assertEquals(LocalSdkBinding.fingerprint(root), planner.sdkDigest());
      evidence.add(manifest.packageId() + "=" + digest.value() + " sdk=" + planner.sdkDigest().value());
      for (var name : List.of("point", "each", "change", "period", "fresh")) {
        String kind = name.equals("point") ? "POINT" : "HTTP";
        var resource = new ConfigurationJsonCodec().canonicalize("""
            {"spaceId":"field-test","objectId":"P101","bindingRevision":"7","kind":"%s","fields":{"dp":{"type":"FLOAT64","unit":"MPa"}}}
            """.formatted(kind));
        var target = id("joint-" + name);
        var binding = new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
            resource.fingerprint(), resource.value(), Set.of(kind.equals("POINT") ? "point.write" : "result.publish"));
        var ctx = new ResolveContext(id(name), REV, Map.of(target, binding), Set.of("PORT_DISCOVERY_V1"));
        try (var plan = planner.prepare(SPACE, material, ctx, config(name, kind), Defaults.PRESERVE_MISSING, check)) {
          assertEquals("OK", plan.discover(LIMIT).code());
          var resolved = plan.resolve(input, LIMIT);
          assertEquals("OK", resolved.code(), resolved.toString());
          var node = ResolvedNodeJson.read(ResolvedNodeJson.write(resolved.resolved()));
          assertEquals(digest, node.packageDigest());
          var context = new OperatorExecutionContext(PART.runScope(), node, ctx.resources());
          try (var scope = new PluginInvocationScope(factory.getClass().getClassLoader())) {
            var sink = assertInstanceOf(ReceiptOutput.class, factory.create(node, context));
            sink.open();
            opened.add(sink);
            branches.add(new OutputBranches.Branch(node, binding, sink));
          }
        }
      }
    }
    outputs = new OutputBranches(PART, input.byPort().get("result").get(0), branches);
    for (var branch : branches) {
      var node = branch.node().nodeId();
      initial.put(node, outputs.policy(node).initial());
    }
  }

  private static String config(String name, String kind) {
    String policy = switch (name) {
      case "period" -> "\"publish\":\"PERIODIC\",\"periodMillis\":5000";
      case "fresh" -> "\"publish\":\"PERIODIC\",\"periodMillis\":5000,\"repeat\":false";
      case "change" -> "\"publish\":\"ON_CHANGE\",\"compare\":[\"dp\"]";
      default -> "\"publish\":\"EVERY_RESULT\"";
    };
    return """
        {"sourceNode":"calc","sourcePort":"row","structure":"ROW","ruleVersion":"v1","target":"joint-%s","kind":"%s",
         "bindingRevision":"7",%s,"fields":[{"source":"dp","name":"dp","spec":{"type":"FLOAT64","unit":"MPa"}}]}
        """.formatted(name, kind, policy);
  }

  private Candidate<State> process(State prior, Event action) {
    var policies = new HashMap<>(prior.policies());
    var joined = prior.joined();
    var changes = new ArrayList<Change>();
    var points = new ArrayList<PointUpdate>();
    var deliveries = new ArrayList<PartitionUpdate.Output>();
    if (action.kind() == Kind.TIMER) {
      var node = action.trigger().itemId();
      var decision = outputs.policy(node).tick(policies.get(node), action.trigger().offset());
      changes.addAll(decision.changes());
      deliveries.addAll(decision.deliveries());
      policies.put(node, decision.state());
    } else {
      var group = groups.get(action.trigger().offset());
      assertEquals(action, Event.sampling(action.position(), group.sampling()));
      var row = join.invoke(group.sampling(), source.source(group), CLOCK, joined);
      assertEquals(1, row.outputs().size());
      joined = Optional.of(row.state());
      new TreeMap<>(row.state().values()).forEach((key, value) -> changes.add(
          new Change(Store.STATE, row.state().nodeId(), row.state().subject(),
              id(key), PartitionUpdate.encode(value.getBytes(UTF_8)))));

      // 零秒只预热关联状态，计数窗口从下一组开始。
      var result = calculate(calc, group, row.outputs().get(0).value());
      long clock = result.eventTime().instant().toEpochMilli();
      if (clock == 0) {
        assertEquals(new Float64Value(.70), result.payload().field("dp").value());
      } else {
        var identity = new Result(SPACE, PART.runScope(), id("calc"), action.trigger(), id("row"), 0);
        var candidate = outputs.accept(policies, identity, new EventRecord(identity.outputId(), result, Map.of()), clock);
        candidate.decisions().forEach((node, decision) -> policies.put(node, decision.state()));
        changes.addAll(candidate.changes());
        points.addAll(candidate.points());
        deliveries.addAll(candidate.deliveries());
      }
    }

    var step = new Step(action.position(), action.kind(), action.trigger(), action.source(),
        changes, points, List.of(), deliveries);
    return new Candidate<>(new State(joined, Map.copyOf(policies)), step);
  }

  private void sampleAt(long offset, long second, Map<String, Double> values) {
    var group = sample(snapshot, "P101", offset, second * 1000, values);
    var old = groups.putIfAbsent(offset, group);
    if (old != null) {
      assertTrue(group.sampling().rule().accept(group.sampling().reports().get(0),
          Optional.of(old.sampling().reports().get(0)), Optional.empty()).isEmpty());
      evidence.add("deduplicated source offset=" + offset);
    }
  }

  private Event timer(long position, String node, long millis) {
    var trigger = outputs.policy(id(node)).timer(millis);
    return new Event(position, Kind.TIMER, trigger, PartitionUpdate.encode((node + "-" + millis).getBytes(UTF_8)));
  }

  private List<Event> timeline() {
    sampleAt(0, 0, Map.of("inlet", .50, "outlet", 1.20));
    sampleAt(2, 1, Map.of("inlet", .55));
    sampleAt(4, 3, Map.of("outlet", 1.35));
    sampleAt(5, 4, Map.of("inlet", .60));
    sampleAt(5, 4, Map.of("inlet", .60));
    sampleAt(6, 6, Map.of("inlet", .60));
    sampleAt(7, 8, Map.of("inlet", .65, "outlet", 1.50));

    // 定时动作只带计划时间，不消耗阶段输入位置。先触发一次无首值的周期。
    var events = new ArrayList<Event>();
    long position = 0;
    events.add(timer(position, "period", 0));
    for (var entry : groups.entrySet()) {
      if (entry.getKey() == 6) {
        events.add(timer(position, "period", 5000));
        events.add(timer(position, "fresh", 5000));
      }
      events.add(Event.sampling(position++, entry.getValue().sampling()));
    }
    for (long at : List.of(10000L, 15000L)) {
      events.add(timer(position, "period", at));
      events.add(timer(position, "fresh", at));
    }
    return events;
  }

  private List<Step> replay(SchedulerKafka broker, List<Event> events, int batch) throws Exception {
    var log = broker.newLog();
    var capacity = new Capacity(32, 200_000);
    var limits = new Limits(2, 1, 1, 1, capacity, capacity, new Capacity(batch, 200_000), Duration.ofSeconds(15), true);
    var first = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var retained = new ArrayList<Attempt>();
    var pool = new PartitionScheduler<State>(limits, (space, run, version, stage, key) -> id("p0"));
    try (var journal = broker.open(log, START, VERSION, WRITER)) {
      try (pool) {
        // 测试保管回调暂缓首批，确保其余事件已全部入队，消除合批时序差异。
        pool.register(WRITER, START, VERSION, new State(Optional.empty(), Map.copyOf(initial)), new Quota(1, 1, 1),
            this::process, candidate -> {
              retained.add(candidate.reference());
              if (candidate.predecessor().commitSeq() == 0) {
                first.countDown();
                try {
                  assertTrue(release.await(30, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(interrupted);
                }
              }
            }, journal);
        assertEquals(Admission.ACCEPTED, pool.offer(WRITER, events.get(0)));
        assertTrue(first.await(30, TimeUnit.SECONDS), () -> pool.status(WRITER).toString());
        try {
          for (var event : events.subList(1, events.size())) {
            assertEquals(Admission.ACCEPTED, pool.offer(WRITER, event));
          }
          assertEquals(START, pool.status(WRITER).head());
        } finally {
          release.countDown();
        }
        long limit = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (pool.status(WRITER).phase() != Phase.IDLE && System.nanoTime() < limit) {
          var status = pool.status(WRITER);
          if (status.failure() != null) throw new AssertionError(status.failure());
          Thread.sleep(25);
        }
        assertEquals(Phase.IDLE, pool.status(WRITER).phase(), () -> pool.status(WRITER).toString());
        assertEquals(groups.size(), journal.head().nextPosition());
        assertEquals(Phase.CANCELLED, pool.cancel(WRITER));
      } finally {
        assertTrue(pool.awaitTermination(Duration.ofSeconds(30)));
      }
    }

    // 换代后只使用原引用确认过的步骤，禁止用候选结果代替回读。
    var steps = new ArrayList<Step>();
    try (var recovered = broker.open(log, START, VERSION, new Permit(PART, 2, id("new-owner")))) {
      assertEquals(retained.size(), recovered.head().commitSeq());
      assertEquals(groups.size(), recovered.head().nextPosition());
      assertEquals(batch == 1 ? 13 : 9, retained.size());
      for (var attempt : retained) {
        assertEquals(Outcome.COMMITTED, recovered.lookup(attempt).outcome());
        var committed = recovered.committed(attempt.result().commitSeq());
        assertEquals(attempt, committed.reference());
        steps.addAll(committed.steps());
        evidence.add("batch=" + batch + " recovered seq=" + attempt.result().commitSeq()
            + " steps=" + committed.steps().size() + " next=" + attempt.result().nextPosition()
            + " digest=" + attempt.result().frameDigest().value());
      }
      evidence.add("batch=" + batch + " confirmed=" + retained.size() + " epoch=2 " + log);
    }
    assertEquals(events.size(), steps.size());
    var bytes = WorkerPreparationCodec.write(steps).getBytes(UTF_8);
    Files.write(Path.of("target/joint-recovered-" + batch + ".json"), bytes);
    evidence.add("batch=" + batch + " steps=" + steps.size() + " digest=" + PackageDigest.ofBytes(bytes).value());
    return steps;
  }

  private record Reading(long plannedMillis, int originalSeconds, double dp) {
    Reading(int originalSeconds, double dp) { this(-1, originalSeconds, dp); }
  }

  private void verify(List<Step> steps) throws Exception {
    var json = JsonMapper.builder().build();
    var values = new TreeMap<String, List<Reading>>();
    var updates = new HashSet<String>();
    var effects = new HashSet<Identity>();
    var identities = new HashMap<Integer, String>();
    for (var step : steps) {
      for (var change : step.changes()) {
        if (change.node().equals(id("join"))) continue;
        var state = outputs.policy(change.node()).restore(change);
        if (state.clock() == 0) assertEquals(PublicationPolicy.Status.NO_VALUE, state.status());
        if (state.clock() == 15000 && change.node().equals(id("fresh"))) {
          assertEquals(PublicationPolicy.Status.NO_NEW_RESULT, state.status());
        }
      }
      for (var point : step.points()) {
        var body = json.readTree(PartitionUpdate.decode(point.payload()));
        assertTrue(updates.add(body.get("updateId").stringValue()));
        var time = body.get("eventTime");
        assertEquals(time, body.at("/fieldTimes/dp"));
        assertEquals(time, body.get("resultTime"));
        assertEquals(0, time.get("nanoAdjustment").intValue());
        int original = time.get("epochSeconds").intValue();
        var expected = new Result(SPACE, PART.runScope(), id("calc"), step.trigger(), id("row"), 0).outputId().value();
        assertEquals(expected, body.get("outputId").stringValue());
        assertNull(identities.put(original, expected));
        values.computeIfAbsent("point", k -> new ArrayList<>()).add(new Reading(original, body.at("/fields/dp").doubleValue()));
      }
      for (var output : step.deliveries()) {
        var bytes = PartitionUpdate.decode(output.payload());
        var delivery = output.delivery();
        assertEquals(delivery.payloadDigest(), PackageDigest.ofBytes(bytes));
        assertTrue(effects.add(delivery.effectId()));
        var body = json.readTree(bytes);
        assertEquals("P101", body.get("objectId").stringValue());
        assertEquals("MPa", body.at("/units/dp").stringValue());
        assertEquals(body.get("eventTime"), body.at("/fieldTimes/dp"));
        assertEquals(0, body.at("/eventTime/nanoAdjustment").intValue());
        int original = body.at("/eventTime/epochSeconds").intValue();
        assertEquals(identities.get(original), body.get("outputId").stringValue());

        boolean timer = step.kind() == Kind.TIMER;
        assertEquals(timer, body.has("plannedAt"));
        if (timer) assertEquals(step.trigger().offset(), body.get("plannedAt").longValue());
        else assertEquals(identities.get(original), delivery.result().outputId().value());
        String target = delivery.target().targetId().value();
        var reading = new Reading(timer ? step.trigger().offset() : -1, original, body.at("/fields/dp").doubleValue());
        values.computeIfAbsent(target, k -> new ArrayList<>()).add(reading);
      }
    }

    var each = List.of(new Reading(1, .65), new Reading(3, .80), new Reading(4, .75), new Reading(6, .75), new Reading(8, .85));
    assertEquals(each, values.get("joint-each"));
    assertEquals(each, values.get("point"));
    assertEquals(List.of(each.get(0), each.get(1), each.get(2), each.get(4)), values.get("joint-change"));
    var periodic = List.of(new Reading(5000, 4, .75), new Reading(10000, 8, .85), new Reading(15000, 8, .85));
    assertEquals(periodic, values.get("joint-period"));
    assertEquals(periodic.subList(0, 2), values.get("joint-fresh"));
    assertEquals(5, updates.size());
    assertEquals(14, effects.size());
    evidence.add("window=(0,10] counts=5/4/2 point=5, at=15 repeat=1 fresh=0");
  }
}
