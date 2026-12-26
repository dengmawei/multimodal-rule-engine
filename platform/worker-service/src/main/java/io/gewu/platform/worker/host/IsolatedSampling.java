package io.gewu.platform.worker.host;

import static io.gewu.platform.plan.SamplingTrial.*;
import static io.gewu.platform.worker.host.TrialInput.text;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.publication.PublicationPolicy;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 一次调用独占所有实例、键状态和虚拟时钟。只使用宿主候选接口，异常时整份报告作废。 */
final class IsolatedSampling {
  private record Key(Identity node, Identity subject) {}
  private record Produced(Result result, EventRecord event, SamplingEvent sampling) {}

  private final Command command;
  private final Identity space;
  private final Identity run;
  private final List<NodeSpec> nodes;
  private final Map<String, NodeSpec> sources = new HashMap<>();
  private final Map<Identity, List<EdgeSpec>> incoming = new HashMap<>();
  private final Map<Identity, SamplingGroupRunner> runners = new HashMap<>();
  private final Map<Key, SamplingGroupRunner.Snapshot> states = new HashMap<>();
  private final Map<Key, Sink> sinks = new LinkedHashMap<>();
  private final List<Observation> observations = new ArrayList<>();
  private int total;
  private int bytes;
  private int ticks;

  IsolatedSampling(Command command, ExecutionPlan plan, List<NodeSpec> nodes) {
    this.command = command;
    this.space = new Identity(command.spaceId());
    this.run = new Identity(command.runScope());
    this.nodes = nodes;
    plan.exchanges().forEach(e -> route(e.edge()));
    plan.stages().forEach(stage -> stage.internalEdges().forEach(this::route));
    for (var node : nodes) if (node.role() == Role.SOURCE) sources.put(node.resolved().nodeId().value(), node);
    for (var row : command.fixture().rows()) points(command.spaceId(), sources.get(row.sourceNodeId()), row);
  }

  private void route(EdgeSpec edge) {
    incoming.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
  }

  void bind(NodeSpec spec, Manifest manifest, OperatorFactory factory, PassiveOperatorLoader.OwnedPreparation owner) {
    var node = spec.resolved();
    var id = node.nodeId();
    var context = new OperatorExecutionContext(run, node, spec.resourceSnapshots());
    var loader = factory.getClass().getClassLoader();
    try (var invocation = new PluginInvocationScope(loader)) {
      var operator = factory.create(node, context);
      PassiveOperatorLoader.holdPlugin(operator::close, loader, owner);
      operator.open();
      var edges = incoming.getOrDefault(id, List.of());
      if (spec.role() == Role.SINK) {
        var target = spec.resourceSnapshots().values().iterator().next();
        for (var subject : OutputObjects.allowed(target)) {
          require(sinks.size() < 4096, "TRIAL_EXECUTION_LIMIT");
          sinks.put(new Key(id, subject), new Sink(spec, edges.get(0), (ReceiptOutput) operator, subject));
        }
      } else {
        var contracts = new HashMap<String, EventContract>();
        for (var edge : edges) {
          var old = contracts.put(edge.to().portId().value(), edge.contract());
          require(old == null || old.equals(edge.contract()), "TRIAL_PORT_CONFLICT");
        }
        runners.put(id, new SamplingGroupRunner(manifest, node, context, operator, contracts));
      }
    }
  }

  Evidence execute(ExecutionPlan plan) {
    var fixture = command.fixture();
    int position = 0;
    for (var row : fixture.rows()) {
      // 同时刻先收齐输入，下一次推进才触发该刻定时器，终点也结算。
      advance(row.atMillis() - 1);
      var input = TrialInput.of(space.value(), sources.get(row.sourceNodeId()), row, position);
      var outputs = new HashMap<PortRef, List<Produced>>();
      for (var spec : nodes) {
        var node = spec.resolved().nodeId();
        var edges = incoming.getOrDefault(node, List.of());
        if (spec.role() == Role.SOURCE) {
          if (!node.value().equals(row.sourceNodeId())) continue;
          var key = new Key(node, input.event().rule().subjectId());
          var candidate = runners.get(node).source(input.event(), input.readings(), TrialInput.time(row.atMillis()),
              Optional.ofNullable(states.get(key)));
          collect(outputs, key, candidate, input.event(), spec, position);
        } else if (spec.role() == Role.SINK) {
          if (row.atMillis() <= fixture.startMillis()) continue;
          for (var item : outputs.getOrDefault(edges.get(0).from(), List.of())) {
            var sink = sinks.get(new Key(node, item.sampling().rule().subjectId()));
            if (sink != null) sink.accept(item, position, row.atMillis());
          }
        } else {
          evaluate(spec, edges, outputs, position, row.atMillis());
        }
      }
      position++;
    }
    advance(fixture.endMillis());
    return new Evidence(run.value(), plan.planFingerprint().value(), fixture.digest(), command.selectedNodeId(),
        nodes.stream().map(n -> n.resolved().nodeId().value()).toList(), position, total,
        observations.size() != total, List.copyOf(observations));
  }

  private void evaluate(NodeSpec spec, List<EdgeSpec> edges, Map<PortRef, List<Produced>> outputs,
                        int position, long at) {
    var node = spec.resolved().nodeId();
    var inputs = new ArrayList<InputEvent>();
    SamplingEvent sampling = null;
    Identity member = null;
    for (var edge : edges) {
      for (var item : outputs.getOrDefault(edge.from(), List.of())) {
        var event = item.sampling();
        if (SamplingPlan.groupsMembers(spec, edge.contract())) {
          // 只有此边可换组键。原成员实体和组身份同时保留，不能用客户端指定的组扩充名单。
          var relation = spec.resourceSnapshots().values().iterator().next().description();
          member = event.rule().subjectId();
          require(new TextValue(member.value()).equals(item.event().entityKey())
              && ((ObjectValue) relation.values().get("members")).values().containsKey(member.value()),
              "TRIAL_MEMBER_DENIED");
          var rule = event.rule();
          event = new SamplingEvent(1, new SamplingEvent.Rule(rule.device(), new Identity(text(relation, "group")),
              rule.policy(), rule.requiredPoints()), event.reports());
        }
        require(sampling == null || sampling.equals(event), "TRIAL_GROUP_MISMATCH");
        sampling = event;
        inputs.add(new InputEvent(edge.to().portId().value(), item.event()));
      }
    }
    if (sampling == null) return;
    var key = new Key(node, sampling.rule().subjectId());
    var candidate = runners.get(node).invoke(sampling, inputs, TrialInput.time(at),
        Optional.ofNullable(states.get(key)), member);
    collect(outputs, key, candidate, sampling, spec, position);
  }

  private void collect(Map<PortRef, List<Produced>> outputs, Key key, SamplingGroupRunner.Candidate candidate,
                       SamplingEvent event, NodeSpec spec, int position) {
    states.put(key, candidate.state());
    var report = event.reports().get(0);
    var trigger = new Trigger(report.position().stream().sourceInstanceId(), 0, position, candidate.groupId(), key.subject());
    if (candidate.outputs().isEmpty()) {
      observe(new Observation(position, report.timestampMillis(), key.node().value(), key.subject().value(),
          null, "NO_OUTPUT", null));
    }
    for (var emission : candidate.outputs()) {
      var port = new PortRef(key.node(), new Identity(emission.portId()));
      var list = outputs.computeIfAbsent(port, ignored -> new ArrayList<>());
      var result = new Result(space, run, key.node(), trigger, port.portId(), list.size());
      var record = new EventRecord(result.outputId(), emission.value(), Map.of());
      require(record.entityKey().equals(new TextValue(key.subject().value())), "TRIAL_ENTITY_MISMATCH");
      list.add(new Produced(result, record, event));

      var schema = new TreeMap<String, ValueType.FieldSpec>();
      spec.resolved().outputContracts().get(emission.portId()).fields()
          .forEach((name, field) -> schema.put(name, new ValueType.FieldSpec(field.type(), field.required())));
      var fields = new PublicValueJsonCodec().encodeCanonical(record.payload(), new ValueType.ObjectType(schema));
      observe(new Observation(position, report.timestampMillis(), key.node().value(), key.subject().value(),
          emission.portId(), "EMITTED", fields));
    }
  }

  private void advance(long through) {
    while (true) {
      var next = sinks.values().stream().mapToLong(s -> s.next).min().orElse(Long.MAX_VALUE);
      if (next > through) return;
      for (var sink : sinks.values()) if (sink.next == next) {
        require(++ticks <= 4096, "TRIAL_TIMER_LIMIT");
        sink.capture(sink.branch.policy(sink.id).tick(sink.state, next), -1, next);
        sink.next = Math.addExact(next, sink.period);
      }
    }
  }

  private void observe(Observation row) {
    require(++total <= 16384, "TRIAL_EXECUTION_LIMIT");
    if (total != observations.size() + 1 || total > command.fixture().captureLimit()) return;
    bytes += WorkerPreparationCodec.write(row).getBytes(UTF_8).length;
    // 双版合并后还要容纳输入、覆盖范围和断言，工作台整份 JSON 响应上限为 1 MiB。
    if (bytes <= 307200) observations.add(row);
  }

  /** 与正式输出共用策略。只保留候选中面向用户的字段，丢弃点更新和投递责任。 */
  private final class Sink {
    final Identity id;
    final String object;
    final OutputBranches branch;
    final long period;
    long next = Long.MAX_VALUE;
    PublicationPolicy.State state;

    Sink(NodeSpec spec, EdgeSpec edge, ReceiptOutput operator, Identity subject) {
      var node = spec.resolved();
      id = node.nodeId();
      var config = node.canonicalConfig().value();
      var resource = spec.resourceSnapshots().values().iterator().next();
      object = subject.value();
      var partition = new PartitionCommit.Partition(space, run, new Identity(text(config, "ruleVersion")),
          id, new Identity("isolated"));
      var source = new InputContracts.Binding(edge.edgeId(), edge.from().nodeId(), edge.from().portId().value(),
          edge.contract());
      branch = new OutputBranches(partition, source, List.of(new OutputBranches.Branch(node, resource, operator)), subject);
      state = branch.policy(id).initial();
      period = "PERIODIC".equals(text(config, "publish"))
          ? ((DecimalValue) config.values().get("periodMillis")).value().longValueExact() : 0;
      if (period > 0) next = Math.multiplyExact(command.fixture().startMillis() / period + 1, period);
    }

    void accept(Produced item, int position, long at) {
      if (!new TextValue(object).equals(item.event().entityKey())) return;
      var candidate = branch.accept(Map.of(id, state), item.result(), item.event(), at);
      capture(candidate.decisions().get(id), position, at);
    }

    void capture(PublicationPolicy.Decision decision, int position, long at) {
      state = decision.state();
      String fields = null;
      if (decision.status() == PublicationPolicy.Status.PUBLISHED) {
        var payload = decision.points().isEmpty() ? decision.deliveries().get(0).payload()
            : decision.points().get(0).payload();
        fields = JSON.readTree(PartitionUpdate.decode(payload)).get("fields").toString();
      }
      observe(new Observation(position, at, id.value(), object, "result", decision.status().name(), fields));
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
}
