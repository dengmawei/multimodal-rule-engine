package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.DeliveryJournal;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline;
import java.util.*;

/** 同一原报到同一阶段的全部端口作为一条交接。阶段的输入顺序由接管日志固定，不能按字段拆报。 */
final class SamplingTopology {
  record Reading(SamplingEvent sample, long clock, List<InputEvent> inputs, Identity member) {}
  record Produced(Result result, EventRecord event) {}
  private record Row(PortRef port, int ordinal, String event) {}
  private record Message(Identity stage, Trigger original, String sampling, long clock, List<Row> rows) {}

  final StageSpec stage;
  final List<ExchangeSpec> incoming;
  private final Map<Identity, List<ExchangeSpec>> outgoing = new LinkedHashMap<>();
  private final Map<Identity, NodeSpec> nodes;
  private final Partition id;
  private final LogicalPartitionPlan layout;
  private final EventRecordJsonCodec records = new EventRecordJsonCodec();
  private final SamplingEventJsonCodec samples = new SamplingEventJsonCodec();

  SamplingTopology(ExecutionPlan plan, LogicalPartitionPlan layout, StageSpec stage, Partition id,
                   Map<Identity, NodeSpec> nodes) {
    this.stage = stage;
    this.id = id;
    this.layout = layout;
    this.nodes = nodes;
    incoming = plan.exchanges().stream().filter(e -> e.toStage().equals(stage.stageId())).toList();
    for (var e : plan.exchanges()) {
      if (e.fromStage().equals(stage.stageId()))
        outgoing.computeIfAbsent(e.toStage(), ignored -> new ArrayList<>()).add(e);
    }
    if (incoming.stream().anyMatch(e -> !e.edge().to().nodeId().equals(stage.nodeIds().get(0))))
      throw new IllegalArgumentException("GRAPH_NON_ENTRY_EDGE");
  }

  Identity domain() { return stage.demands().partition().keyDomain(); }

  void requireSink(RuntimeSamplingStage.Binding session, RuntimeCommit.Partition partition) {
    if (stage.nodeIds().size() != 1 || incoming.size() != 1)
      throw new IllegalArgumentException("GRAPH_SINGLE_RESULT_REQUIRED");
    var node = nodes.get(stage.nodeIds().get(0));
    var from = incoming.get(0).edge().from();
    var config = node.resolved().canonicalConfig().value();
    var target = new Identity(((TextValue) config.field("target").value()).value());
    var revision = new Revision(((TextValue) config.field("bindingRevision").value()).value());
    var binding = new DeliveryJournal.Binding(partition, from.nodeId(), from.portId(), target, revision);
    var point = new TextValue("POINT").equals(config.field("kind").value());
    session.delivery().requireSession(session.receipts(), binding, point);
  }

  /** 下游必须从已确认原批派生 Transfer。原报随业务键换组，不能把接管序号用作业务触发。 */
  Event transferred(long position, RuntimeCommit.Transfer transfer, RuntimeCommit.Calculation calculation,
                    byte[] bytes) {
    var route = transfer.route();
    var m = WorkerPreparationCodec.read(bytes, Message.class);
    var sample = samples.readEvent(m.sampling());
    var original = RuntimeIdentities.sampling(sample, transfer.originalKey().domain(), List.of());
    if (!m.stage().equals(transfer.upstream().partition().stageId())
        || !route.destinationStage().equals(id.stageId()) || !route.destinationPartition().equals(id.partitionId())
        || !route.payloadDigest().equals(PackageDigest.ofBytes(bytes))
        || !original.key().equals(transfer.originalKey()) || !original.triggerId().equals(transfer.triggerId())
        || !m.original().triggerId().equals(transfer.triggerId()))
      throw new IllegalArgumentException("GRAPH_HANDOFF_CONFLICT");

    var expected = calculation.results().stream().filter(item -> incoming.stream().anyMatch(edge ->
        edge.fromStage().equals(m.stage()) && edge.edge().from().equals(new PortRef(item.nodeId(), item.portId()))))
        .collect(java.util.stream.Collectors.toSet());
    for (var row : m.rows()) {
      var event = records.decode(row.event());
      var result = SamplingFrame.result(row.port(), event, m.clock(), List.of());
      if (!expected.remove(result)) throw new IllegalArgumentException("GRAPH_HANDOFF_RESULT");
    }
    if (!expected.isEmpty()) throw new IllegalArgumentException("GRAPH_HANDOFF_RESULT");

    var subject = route.destinationKey().value();
    if (!subject.equals(original.key().value())) {
      if (stage.role() == Role.SINK) throw new IllegalArgumentException("GRAPH_SINK_KEY_CHANGED");
      var rule = sample.rule();
      sample = new SamplingEvent(1, new SamplingEvent.Rule(rule.device(), subject, rule.policy(),
          rule.requiredPoints()), sample.reports());
    }
    return event(position, sample, bytes);
  }

  static Event event(long position, SamplingEvent sample, byte[] bytes) {
    var offset = sample.reports().get(0).offset();
    var trigger = new Trigger(offset.source().sourceInstanceId(), offset.partition(), offset.position(),
        SamplingEventJsonCodec.sampleGroupId(sample), sample.rule().subjectId());
    return new Event(position, Kind.INPUT, trigger, PartitionUpdate.encode(bytes));
  }

  Map<String, EventContract> contracts(Identity node) {
    var ports = new HashMap<String, EventContract>();
    var edges = new ArrayList<>(stage.internalEdges());
    incoming.forEach(e -> edges.add(e.edge()));
    for (var edge : edges) {
      if (!edge.to().nodeId().equals(node)) continue;
      var old = ports.putIfAbsent(edge.to().portId().value(), edge.contract());
      if (old != null && !old.equals(edge.contract())) throw new IllegalArgumentException("GRAPH_PORT_CONFLICT");
    }
    return ports;
  }

  /** 用已授权资产快照将共享入口的整报还原为 SDK 读数。输入包还会复查角色、时间、位置和快照。 */
  Reading source(Event event, MultiRoleSnapshot snapshot, MultiRoleSnapshot.Resolver resolver) {
    return source(event, snapshot, resolver, id.spaceId(), nodes.get(stage.nodeIds().get(0)));
  }

  static Reading source(Event event, MultiRoleSnapshot snapshot, MultiRoleSnapshot.Resolver resolver,
                        Identity space, NodeSpec spec) {
    var frame = BranchTimeline.Frame.decode(event.source());
    if (frame.action() != BranchTimeline.Action.DATA || !event.trigger().groupId().equals(frame.subject()))
      throw new IllegalArgumentException("GRAPH_TIMELY_DATA_REQUIRED");
    var sample = frame.sample();
    var report = sample.reports().get(0);
    var position = report.position();
    var stream = snapshot.content().streams().stream().filter(s -> s.ref().equals(position.stream()))
        .findFirst().orElseThrow(() -> new IllegalArgumentException("GRAPH_REPORT_CONFLICT"));
    if (!space.equals(stream.ref().spaceId())
        || !event.trigger().sourceInstance().equals(stream.ref().sourceInstanceId())
        || event.trigger().sourcePartition() != position.partition() || event.trigger().offset() != position.position())
      throw new IllegalArgumentException("GRAPH_REPORT_CONFLICT");

    SamplingSelection.requirePoints(spec, snapshot, frame);

    var inputs = new ArrayList<InputEvent>();
    for (var row : SourceReport.read(stream, frame)) {
      if (!frame.points().contains(row.field().pointCode())) continue;
      var resolved = resolver.resolve(row).orElseThrow();
      var point = resolved.target().businessPoint();
      var role = resolved.target().componentRole();
      if (!point.assetId().equals(frame.subject()) || !row.deviceId().equals(report.deviceId())
          || row.timestampMillis() != report.timestampMillis() || !spec.resolved().outputContracts().containsKey(role.value()))
        throw new IllegalArgumentException("GRAPH_READING_MISMATCH");

      var item = new Identity(PlanningFingerprint.of("graph-reading-v1", List.of(event.trigger().triggerId(), role)).value());
      var payload = new ObjectValue(Map.of("pointId", new TextValue(point.businessPointId().value()),
          "value", row.value(), "snapshot", new TextValue(snapshot.ref().contentDigest().value()),
          "partition", new Int32Value(position.partition()), "offset", new Int64Value(position.position())));
      var value = new OutputRecord("INPUT", new TextValue(frame.subject().value()), time(row.timestampMillis()), payload,
          new Quality(Set.of("ORIGINAL_VALID"), null, List.of(item)), new RecordChange.Append());
      inputs.add(new InputEvent(role.value(), new EventRecord(item, value, Map.of())));
    }
    if (inputs.isEmpty() || inputs.size() != frame.points().size())
      throw new IllegalArgumentException("GRAPH_READINGS_INCOMPLETE");
    return new Reading(sample, frame.recordedAtMillis(), inputs, null);
  }

  static TimestampValue time(long millis) {
    var instant = java.time.Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  Produced produce(Trigger trigger, PortRef port, int ordinal, OutputRecord value) {
    if (!value.entityKey().equals(new TextValue(trigger.groupId().value())))
      throw new IllegalArgumentException("GRAPH_ENTITY_MISMATCH");
    var result = new Result(id.spaceId(), id.runScope(), port.nodeId(), trigger, port.portId(), ordinal);
    return new Produced(result, new EventRecord(result.outputId(), value, Map.of()));
  }

  private static Identity messageId(Identity stage, Trigger trigger, Identity target) {
    return new Identity(PlanningFingerprint.of("sampling-stage-v1", List.of(stage, trigger.triggerId(), target)).value());
  }

  private RuntimeCommit.Handoff route(Identity from, Identity partition, Trigger trigger, Identity to, String payload) {
    var source = new RuntimeCommit.Partition(id.spaceId(), id.runScope(), id.version(), from, partition);
    var domain = layout.request().stages().stream().filter(s -> s.stageId().equals(from)).findFirst()
        .orElseThrow().partition().keyDomain();
    var key = new RuntimeCommit.BusinessKey(domain, trigger.groupId());
    var calculation = new RuntimeCommit.Calculation(key, null, trigger.triggerId(), List.of());
    return layout.handoff(source, List.of(calculation), 0, to, PackageDigest.ofBytes(PartitionUpdate.decode(payload)));
  }

  List<StageInput> send(Reading reading, Trigger trigger, Map<PortRef, List<Produced>> produced) {
    var result = new ArrayList<StageInput>();
    for (var entry : outgoing.entrySet()) {
      var target = entry.getKey();
      var rows = new ArrayList<Row>();
      var seen = new HashSet<PortRef>();
      for (var edge : entry.getValue()) {
        var port = edge.edge().from();
        if (!seen.add(port)) continue;
        for (var item : produced.getOrDefault(port, List.of()))
          rows.add(new Row(port, item.result().outputOrdinal(), records.encode(item.event())));
      }
      if (rows.isEmpty()) continue;
      var message = new Message(id.stageId(), trigger, samples.writeEvent(reading.sample()), reading.clock(), rows);
      var payload = PartitionUpdate.encode(WorkerPreparationCodec.write(message).getBytes(UTF_8));
      var route = route(id.stageId(), id.partitionId(), trigger, target, payload);
      result.add(new StageInput(target, route.destinationPartition(), messageId(id.stageId(), trigger, target), payload));
    }
    return result;
  }

  private static Message message(Event event) {
    return WorkerPreparationCodec.read(PartitionUpdate.decode(event.source()), Message.class);
  }

  /** 输出阶段沿用上游业务结果身份。交接身份只决定接管顺序，不把同一结果的多个目标改成多个业务结果。 */
  Event project(Event event) {
    var m = message(event);
    var origin = m.original();
    var item = PlanningFingerprint.of("stage-input-v1",
        List.of(m.stage(), origin.triggerId(), messageId(m.stage(), origin, id.stageId())));
    var expected = new Trigger(origin.sourceInstance(), origin.sourcePartition(), origin.offset(),
        new Identity(item.value()), event.trigger().groupId());
    if (!event.trigger().equals(expected)) throw new IllegalArgumentException("GRAPH_HANDOFF_TRIGGER");
    if (stage.role() != Role.SINK) return event;
    if (!origin.groupId().equals(expected.groupId())) throw new IllegalArgumentException("GRAPH_SINK_KEY_CHANGED");
    return new Event(event.position(), event.kind(), origin, event.source());
  }

  long clock(Event event) { return message(event).clock(); }

  Reading receive(Event event) {
    var m = message(event);
    var edges = incoming.stream().filter(e -> e.fromStage().equals(m.stage())).map(ExchangeSpec::edge).toList();
    if (edges.isEmpty() || m.rows().isEmpty() || m.clock() < 0)
      throw new IllegalArgumentException("GRAPH_HANDOFF_MISMATCH");
    var sample = samples.readEvent(m.sampling());
    var original = m.original();
    var subject = event.trigger().groupId();
    var key = new RuntimeCommit.BusinessKey(new Identity(edges.get(0).contract().keySemantics().kind()),
        original.groupId());
    var route = route(m.stage(), layout.partition(m.stage(), key), original, id.stageId(), event.source());
    if (!sample.rule().subjectId().equals(original.groupId()) || !route.destinationKey().value().equals(subject)
        || !route.destinationPartition().equals(id.partitionId()) || sample.rule().policy() != SamplingEvent.Policy.PER_REPORT)
      throw new IllegalArgumentException("GRAPH_HANDOFF_KEY");

    var inputs = new ArrayList<InputEvent>();
    var counts = new HashMap<PortRef, Integer>();
    for (var row : m.rows()) {
      var port = row.port();
      var record = records.decode(row.event());
      var result = new Result(id.spaceId(), id.runScope(), port.nodeId(), original, port.portId(), row.ordinal());
      if (row.ordinal() != counts.merge(port, 1, Integer::sum) - 1 || !result.outputId().equals(record.eventId())
          || !new TextValue(original.groupId().value()).equals(record.entityKey()))
        throw new IllegalArgumentException("GRAPH_HANDOFF_ROW");
      var matches = edges.stream().filter(e -> e.from().equals(port)).toList();
      if (matches.isEmpty()) throw new IllegalArgumentException("GRAPH_HANDOFF_EDGE");
      for (var edge : matches) inputs.add(new InputEvent(edge.to().portId().value(), record));
    }

    Identity member = null;
    if (SamplingPlan.groupsMembers(nodes.get(stage.nodeIds().get(0)), edges.get(0).contract())) {
      member = original.groupId();
      var rule = sample.rule();
      sample = new SamplingEvent(1, new SamplingEvent.Rule(rule.device(), subject, rule.policy(),
          rule.requiredPoints()), sample.reports());
    }
    return new Reading(sample, m.clock(), inputs, member);
  }
}
