package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.BranchTimeline;
import io.gewu.platform.worker.ingress.EventIngress.Taken;
import java.util.*;

/** 一个串行分区一个日志。输入原件、受管状态、动作、结果和跨阶段交接同帧确认，未决不替换快照。 */
final class EventPartition implements AutoCloseable {
  static final Identity INPUT = new Identity("input");
  static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  record Payload(Taken source, String event, long recordedAt) {}
  record Message(Transfer proof, Payload payload) {
    byte[] identity() { return CODEC.write(proof).getBytes(UTF_8); }
  }

  private final RuntimeJournal journal;
  private final RuntimeArchive archive;
  private final LogicalPartitionPlan layout;
  private final PackageDigest graph;
  private final List<RuntimeCommit> history = new ArrayList<>();
  private int scanned;
  private int offered;
  private final List<String> outputs = new ArrayList<>();
  private final Identity destination;
  private final Identity group;
  private final PowerOutbox outbox;
  private final AlarmOutbox alarmOutbox;
  private final PartitionPlanner.Usage budget;
  final Partition part;
  final ResolvedNode node;
  Snapshot state;
  long late;

  EventPartition(RuntimeJournal journal, RuntimeArchive archive, LogicalPartitionPlan layout, PackageDigest graph,
                 ResolvedNode node, Identity destination) {
    this(journal, archive, layout, graph, node, destination, null);
  }

  EventPartition(RuntimeJournal journal, RuntimeArchive archive, LogicalPartitionPlan layout, PackageDigest graph,
                 ResolvedNode node, Identity destination, Identity group) {
    this(journal, archive, layout, graph, node, destination, group, null);
  }

  EventPartition(RuntimeJournal journal, RuntimeArchive archive, LogicalPartitionPlan layout, PackageDigest graph,
                 ResolvedNode node, Identity destination, Identity group, PowerOutbox outbox) {
    this(journal, archive, layout, graph, node, destination, group, outbox, null);
  }

  EventPartition(RuntimeJournal journal, RuntimeArchive archive, LogicalPartitionPlan layout, PackageDigest graph,
                 ResolvedNode node, Identity destination, Identity group, PowerOutbox outbox, AlarmOutbox alarmOutbox) {
    if (alarmOutbox != null) {
      if (outbox != null) throw new SecurityException("EVENT_TARGET_DENIED");
      alarmOutbox.requireSource(journal, archive, graph, node, group, destination);
    }
    this.alarmOutbox = alarmOutbox;
    this.outbox = outbox;
    this.group = group;
    this.journal = journal;
    this.archive = archive;
    this.layout = layout;
    this.graph = graph;
    this.node = node;
    this.destination = destination;
    var owner = journal.current();
    part = owner.head().partition();
    budget = layout.selected().layouts().stream().filter(s -> s.stageId().equals(part.stageId()))
        .findFirst().orElseThrow().usage().get(0);
    state = new Snapshot(part, Map.of(), 0, 0, 0, null);
    for (long sequence = 1; sequence <= owner.head().commitSeq(); sequence++) {
      var frame = journal.committed(journal.reference(sequence));
      layout.requireFrame(frame);
      var image = read(archive.read(frame.stateDigest()));
      if (!image.graph().equals(graph) || !image.partition().equals(part)
          || !image.actions().equals(frame.pendingActions()) || frame.inputs().size() != 1
          || !INPUT.equals(frame.inputs().get(0).channelId()) || frame.inputs().get(0).nextPosition() != sequence
          || outbox == null && alarmOutbox == null && frame.calculations().stream().flatMap(c -> c.results().stream())
              .anyMatch(r -> !r.targets().isEmpty()))
        throw new IllegalStateException("EVENT_STATE_CONFLICT");
      if (outbox != null) outbox.verify(frame, image.outputs());
      if (alarmOutbox != null) alarmOutbox.events.verify(history, frame, image.outputs());
      archive.read(frame.inputs().get(0).inputDigest());
      frame.handoffs().forEach(h -> archive.read(h.payloadDigest()));
      install(frame, image, image.restore(node, group));
    }
    if (owner.nextPositions().get(INPUT) != (long) history.size()) throw new IllegalStateException("EVENT_INPUT_GAP");
    if (outbox != null) outbox.catchUp(journal);
    if (alarmOutbox != null) alarmOutbox.catchUp();
  }

  private void install(RuntimeCommit frame, Image image, Snapshot snapshot) {
    history.add(frame);
    state = snapshot;
    late = image.late();
    outputs.addAll(image.outputs());
  }

  List<String> outputs() { return List.copyOf(outputs); }
  void check() { journal.current(); }
  int size() { return history.size(); }
  Boundary reference(long sequence) { return journal.reference(sequence); }
  byte[] input(int index) { return archive.read(history.get(index).inputs().get(0).inputDigest()); }

  /** 除物理顺序外，还要匹配每条已消耗交接的原批、序号和原件。 */
  List<Message> remaining(EventPartition prior) {
    var result = new ArrayList<Message>();
    int offset = offered;
    for (int i = scanned; i < prior.history.size(); i++) {
      var frame = prior.history.get(i);
      if (frame.handoffs().isEmpty()) continue;
      var proof = prior.journal.lookup(CODEC.reference(frame));
      for (int ordinal = 0; ordinal < frame.handoffs().size(); ordinal++) {
        var transfer = CODEC.transfer(frame, proof, ordinal);
        var route = transfer.route();
        if (!part.stageId().equals(route.destinationStage()) || !part.partitionId().equals(route.destinationPartition()))
          throw new SecurityException("PARTITION_DENIED");
        var payload = WorkerPreparationCodec.read(archive.read(route.payloadDigest()), Payload.class);
        var message = new Message(transfer, payload);
        if (offset < size()) {
          if (!Arrays.equals(message.identity(), input(offset))) throw new IllegalStateException("EVENT_INPUT_GAP");
        } else result.add(message);
        offset++;
      }
    }
    if (offset < size()) throw new IllegalStateException("EVENT_INPUT_GAP");
    scanned = prior.history.size();
    offered = offset;
    return result;
  }

  /** 派生阶段必须从本分区的已确认原批查证。外部请求不能提供查证结论或替换归档字节。 */
  AlarmBatch confirmed(int index, AlarmChannel.Reserve request, Partition receiver, BranchTimeline.Frame marker) {
    var frame = history.get(index);
    var proof = journal.lookup(CODEC.reference(frame));
    return AlarmBatch.read(request, receiver, marker, frame, proof, archive::read);
  }

  /** 机组链的跨阶段负载是原始事件编码，控制前缀与整批交接引用由下游输入原件持有。 */
  void alarm(byte[] input, Snapshot snapshot, long count, long clock, Calculation cause, List<AlarmBatch.Output> outputs) {
    if (group == null || !cause.key().value().equals(group)) throw new SecurityException("PARTITION_DENIED");
    var targets = new HashMap<Identity, Target>();
    if (alarmOutbox != null) {
      // 先对整批查重，再统一生成原信封交接和旁路责任。冲突不落半批，重复不进入内部计数。
      var selected = alarmOutbox.events.select(history, outputs);
      selected.forEach(item -> targets.put(item.output().event().eventId(), item.target()));
      outputs = selected.stream().map(AlarmEventIndex.Pending::output).toList();
    }
    var calculations = new ArrayList<Calculation>();
    var routes = new ArrayList<Handoff>();
    var values = new ArrayList<String>();
    calculations.add(cause);
    for (var output : outputs) {
      var event = output.event();
      var text = EVENTS.encode(event);
      var port = new Identity("out");
      EVENTS.requireContract(event, node.outputContracts().get(port.value()));
      if (!new PublicValue.TextValue(group.value()).equals(event.entityKey()))
        throw new SecurityException("PARTITION_DENIED");
      var result = event.change() instanceof RecordChange.Upsert update
          ? new RuntimeCommit.Result(node.nodeId(), port, update.resultKey(), update.revision(),
              event.eventTime().instant().toEpochMilli(), null, List.of())
          : SamplingFrame.result(new ExecutionPlan.PortRef(node.nodeId(), port), event, clock,
              alarmOutbox == null ? List.of() : List.of(targets.get(event.eventId())));
      int index = calculations.size() - 1;
      if (!output.trigger().equals(calculations.get(index).triggerId())) {
        calculations.add(new Calculation(cause.key(), output.sample(), output.trigger(), List.of()));
        index++;
      }
      var current = calculations.get(index);
      var results = new ArrayList<>(current.results());
      results.add(result);
      calculations.set(index, new Calculation(current.key(), current.sampleGroupId(), current.triggerId(), results));
      values.add(text);
      if (destination != null)
        routes.add(layout.handoff(part, calculations, index, destination, retain(text.getBytes(UTF_8))));
    }
    commit(input, snapshot, count, values, calculations, routes);
  }

  /** 按日志中的上游原批查证，授权方不能替消费者构造交接或提供载荷。 */
  record Original(Boundary head, List<Transfer> routes) {}

  Original original(int index) {
    var frame = history.get(index);
    var head = CODEC.reference(frame);
    var proof = journal.lookup(head);
    if (proof.outcome() != Outcome.COMMITTED) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    var routes = new ArrayList<Transfer>();
    for (int i = 0; i < frame.handoffs().size(); i++) routes.add(CODEC.transfer(frame, proof, i));
    return new Original(head, List.copyOf(routes));
  }

  EventRecord interval(Transfer transfer) {
    var ref = transfer.upstream();
    var frame = journal.committed(ref);
    CODEC.transfer(frame, journal.lookup(ref), transfer.ordinal()).requireReplay(transfer);
    var raw = archive.read(transfer.route().payloadDigest());
    var event = EVENTS.decode(new String(raw, UTF_8));
    var calc = frame.calculations().get(transfer.route().calculationIndex());
    if (!Arrays.equals(raw, EVENTS.encode(event).getBytes(UTF_8)) || !event.trace().isEmpty()
        || !(event.change() instanceof RecordChange.Append)
        || calc.results().stream().filter(r -> r.nodeId().equals(node.nodeId()) && r.portId().value().equals("out")
            && r.resultKey().equals(event.eventId())
            && r.effectiveAtMillis() == event.eventTime().instant().toEpochMilli()).count() != 1)
      throw new SecurityException("DERIVED_OUTPUT_CONFLICT");
    EVENTS.requireContract(event, node.outputContracts().get("out"));
    return event;
  }

  void meterSource(byte[] raw, Calculation cause, EventRecord event) {
    forwardSource(raw, cause, event);
  }

  /** 一对一来源交接，事件保留原编码，进度交接保留经核实的控制原件。 */
  void forwardSource(byte[] raw, Calculation cause, EventRecord event) {
    var encoded = event == null ? null : EVENTS.encode(event);
    var payload = encoded == null ? raw : encoded.getBytes(UTF_8);
    var handoff = layout.handoff(part, List.of(cause), 0, destination, retain(payload));
    commit(raw, state, late, encoded == null ? List.of() : List.of(encoded), List.of(cause), List.of(handoff));
  }

  private PackageDigest retain(byte[] raw) {
    var digest = PackageDigest.ofBytes(raw);
    archive.retain(digest, raw);
    return digest;
  }

  void source(Taken input, EventRecord event, Calculation calculation) {
    var value = event == null ? null : EVENTS.encode(event);
    var payload = new Payload(input, value, input.frame().recordedAtMillis());
    var calculations = List.of(calculation);
    var route = layout.handoff(part, calculations, 0, destination, retain(bytes(payload)));
    commit(bytes(input), state, late, value == null ? List.of() : List.of(value), calculations, List.of(route));
  }

  /** 供单节点分区复用。调用方校验获准来源和负载，宿主统一处理原报、可信控制、动作与迟到。 */
  void receive(ManagedTimeHost host, Message message, Identity source, int sourcePartition) {
    receive(host, message.payload().source().frame(), message.proof(), source, sourcePartition);
  }

  void receive(ManagedTimeHost host, BranchTimeline.Frame frame, Transfer proof, Identity source, int sourcePartition) {
    var key = proof.route().destinationKey();
    var data = frame.action() == BranchTimeline.Action.DATA;
    if (!key.value().equals(frame.subject()) || !proof.originalKey().equals(key))
      throw new IllegalArgumentException("MANAGED_TRANSFER_MISMATCH");
    var trigger = new ResultDelivery.Trigger(source, sourcePartition,
        data ? frame.reading().report().position().position() : frame.takeoverSeq(), proof.triggerId(), frame.subject());
    var event = new PartitionScheduler.Event(size(), PartitionBatch.Kind.INPUT, trigger, PartitionUpdate.encode(bytes(frame)));
    var cause = data ? RuntimeIdentities.sampling(frame.sample(), key.domain(), List.of())
        : new Calculation(key, null, proof.triggerId(), List.of());
    if (!proof.triggerId().equals(cause.triggerId())) throw new SecurityException("MANAGED_TRANSFER_MISMATCH");

    check();
    managed(CODEC.write(proof).getBytes(UTF_8), cause, host.apply(state, event), frame.recordedAtMillis());
  }

  /** 同一回调允许多个输出。仅显式绑定的功率终点在原批附加交付责任。 */
  void managed(byte[] input, Calculation cause, ManagedTimeHost.Result result, long clock) {
    managed(input, cause, result, clock, List.of());
  }

  void managed(byte[] input, Calculation cause, ManagedTimeHost.Result result, long clock, List<Identity> reports) {
    var calculations = new ArrayList<Calculation>();
    var routes = new ArrayList<Handoff>();
    var values = new ArrayList<String>();
    calculations.add(cause);
    for (var output : result.outputs()) {
      var key = output.owner().key();
      var trigger = output.trigger();
      int index = calculations.size() - 1;
      if (!calculations.get(index).triggerId().equals(trigger) || !calculations.get(index).key().equals(key)) {
        index++;
        calculations.add(new Calculation(key, null, trigger, List.of()));
      }
      var original = calculations.get(index);
      var results = new ArrayList<>(original.results());
      var id = new Identity(digest(List.of("managed-output-v2", part.version(), output.owner(), trigger, output.port(),
          results.size())).value());
      var record = new EventRecord(id, output.value(), Map.of());
      var encoded = EVENTS.encode(record);
      var change = record.change();
      var port = new Identity(output.port());
      if (change instanceof RecordChange.Upsert upsert) {
        boolean completed = new PublicValue.TextValue("FINAL").equals(record.payload().values().get("stage"));
        results.add(new RuntimeCommit.Result(node.nodeId(), port, upsert.resultKey(), upsert.revision(),
            record.eventTime().instant().toEpochMilli(), completed ? clock : null, List.of()));
      } else {
        results.add(SamplingFrame.result(new ExecutionPlan.PortRef(node.nodeId(), port), record, clock,
            outbox == null ? List.of() : outbox.targets(id, encoded.getBytes(UTF_8))));
      }
      calculations.set(index, new Calculation(key, original.sampleGroupId(), trigger, results));
      values.add(encoded);
      if (!reports.isEmpty()) {
        // 两条报告边各有交接序号，引用同一已编码输出，原件只保存一次。
        var digest = retain(encoded.getBytes(UTF_8));
        for (var report : reports) routes.add(layout.handoff(part, calculations, index, report, digest));
      } else if (destination != null) {
        routes.add(layout.handoff(part, calculations, index, destination, retain(bytes(new Payload(null, encoded, clock)))));
      }
    }

    long count = result.decision() == ManagedTimeHost.Decision.LATE ? Math.incrementExact(late) : late;
    commit(input, result.state(), count, values, calculations, routes);
  }

  private void commit(byte[] raw, Snapshot snapshot, long count, List<String> values, List<Calculation> calculations,
                      List<Handoff> routes) {
    var before = journal.current();
    long position = before.nextPositions().get(INPUT);
    if (position != size() || !snapshot.partition().equals(part)) throw new IllegalStateException("EVENT_INPUT_GAP");
    var image = EventStateCodec.of(graph, snapshot, count, values);
    var encoded = bytes(image);
    if (encoded.length > budget.stateBytes() || encoded.length > WorkerPreparationCodec.MAX_BYTES
        || image.actions().size() > budget.timers()) throw new IllegalStateException("EVENT_STATE_LIMIT");
    // 持久化前按实际恢复路径校验嵌套上限和状态描述符，拒绝不可回读的原件。
    if (!read(encoded).restore(node, group).equals(snapshot)) throw new IllegalStateException("EVENT_STATE_CONFLICT");
    var frame = new RuntimeCommit(2, before.head(), before.ownerEpoch(), before.permitId(), before.head().commitSeq() + 1,
        List.of(new Input(INPUT, position, position + 1, retain(raw))), before.stateFormat(),
        PackageDigest.ofBytes(encoded), image.actions(), calculations, routes);
    layout.requireFrame(frame);
    if (alarmOutbox != null) {
      alarmOutbox.events.verify(history, frame, values);
      alarmOutbox.append(frame, before, encoded);
    } else if (outbox == null) {
      journal.append(frame, encoded, ignored -> { throw new SecurityException("EVENT_TARGET_DENIED"); });
    } else {
      outbox.reserve(frame, before);
      journal.append(frame, encoded, outbox::read);
      outbox.catchUp(journal);
    }
    install(frame, image, snapshot);
  }

  /** 只有显式派发的原告警分区能消费已提交责任。恢复、读证和内部交接均不调用。 */
  void publishAlarm(Boundary head) {
    if (alarmOutbox == null || !head.equals(journal.current().head()))
      throw new SecurityException("ALARM_DELIVERY_DENIED");
    alarmOutbox.publishCommitted(head);
  }

  SamplingChannel.Stage evidence() {
    var head = journal.current().head();
    var proof = size() == 0 ? null : new SamplingChannel.Evidence(CODEC.write(journal.committed(head)),
        null, null, 0, 0, 0, 0, 0, List.of());
    return new SamplingChannel.Stage(head, size(), proof);
  }

  @Override public void close() {
    try {
      if (alarmOutbox != null) alarmOutbox.close();
    } finally {
      journal.close();
    }
  }
}
