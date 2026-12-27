package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.MeterChannel.Cutoff;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.ingress.BranchTimeline;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.time.Clock;
import java.util.*;
import java.util.function.Function;

/** 一个报告分区的持久接管序列。原件保留在已提交 delta 批，本支只追加引用、首次接管时刻和本支截止。 */
final class MeterInbox implements Function<Frame, List<InputEvent>> {
  record Receipt(Boundary upstream, Transfer transfer, Cutoff cutoff, Boundary priorSeal, long takenAtMillis) {}
  private record Accepted(Frame frame, InputEvent input) {}
  private final EventPartition delta;
  private final EventPartition target;
  private final Clock clock;
  private final Runnable check;
  private final Map<Identity, ManagedExchange> edges = new LinkedHashMap<>();
  private final Map<Identity, Long> through = new HashMap<>();
  private final Map<Identity, Boundary> seals = new HashMap<>();
  private final Map<Long, Accepted> accepted = new HashMap<>();
  private final Map<Identity, LongSummaryStatistics> arrivals = new HashMap<>();
  private final Map<Identity, Long> closedAt = new HashMap<>();
  private int position;
  private long last = -1;

  MeterInbox(OperatorPlanAdmission.Compiled admitted, EventPartition delta, EventPartition target,
             List<IngressBranch> points, Clock clock, Runnable check) {
    this.delta = delta;
    this.target = target;
    this.clock = clock;
    this.check = check;
    MeterPlan.verify(admitted.graph());
    var stage = target.part.stageId();
    if (!Set.of("shift", "day").contains(stage.value())) throw new SecurityException("DERIVED_TARGET_MISMATCH");
    var exchange = new Identity(stage.value() + ".in");
    var version = new Revision("1");
    var source = new Identity(digest(List.of("meter-edge-v2", admitted.fingerprint(), delta.part, target.part)).value());
    var stream = new DataStreamContract.StreamRef(target.part.spaceId(), source, exchange, version, version);
    for (var point : points) {
      var key = point.subject();
      var lane = new IngressBranch.Input(new IngressBranch.Lane(0, key), List.of(IntervalCoverageContract.ID));
      var branch = new IngressBranch(stream, key, key, Policy.TIMELY, ProgressSource.NONE, 0,
          point.validForMillis(), List.of(lane));
      var grant = new ManagedExchange.Grant(admitted.fingerprint(), exchange, address(delta.part), address(target.part),
          delta.node.packageDigest(), delta.node.configFingerprint(), branch, ManagedExchange.Publication.FIRST_TAKEOVER);
      edges.put(key, new ManagedExchange(admitted, grant));
    }
  }

  private static PartitionCommit.Partition address(Partition part) {
    return new PartitionCommit.Partition(part.spaceId(), part.runScope(), part.version(), part.stageId(), part.partitionId());
  }

  void requireConsumer(Partition part, ResolvedNode node) {
    edges.values().forEach(edge -> edge.requireConsumer(part, node));
  }

  List<IngressBranch> branches() {
    return edges.values().stream().map(edge -> edge.grant().branch()).toList();
  }

  @Override public List<InputEvent> apply(Frame frame) {
    var record = accepted.get(frame.takeoverSeq());
    if (record == null || !record.frame().equals(frame)) throw new SecurityException("DERIVED_FRAME_CONFLICT");
    return List.of(record.input());
  }

  /** 同一批次内保留输出次序。两条边各自查证原引用，不能把另一条边的回执当作本支接管。 */
  void take(ManagedTimeHost host, EventPartition.Original batch) {
    for (var transfer : batch.routes()) {
      var route = transfer.route();
      if (!target.part.stageId().equals(route.destinationStage())) continue;
      var key = route.destinationKey();
      var edge = edges.get(key.value());
      if (edge == null || !key.equals(transfer.originalKey()) || !target.part.partitionId().equals(route.destinationPartition())
          || !batch.head().equals(transfer.upstream())) throw new SecurityException("DERIVED_TARGET_MISMATCH");
      var original = delta.interval(transfer);
      if (!new PublicValue.TextValue(key.value().value()).equals(original.entityKey()))
        throw new SecurityException("DERIVED_OUTPUT_CONFLICT");
      var receipt = receipt(batch.head(), transfer, null, key.value());
      var branch = edge.grant().branch();
      var at = receipt.takenAtMillis();
      var event = edge.deliver(original, at);
      var address = new DataStreamContract.RecordPosition(branch.stream(), 0, position);
      var report = new SamplingEvent.Report(address, key.value(), event.event().eventTime().instant().toEpochMilli(),
          Set.of(IntervalCoverageContract.ID), digest(receipt));
      var reading = new Reading(2, key.value(), report, TimeSource.SAMPLE, at, at, position + 1L, 0, 0, branch.validForMillis());
      var frame = new Frame(key.value(), key.value(), BranchTimeline.Action.DATA, position + 1L, at,
          PartitionUpdate.encode(bytes(receipt)), new RuntimeJsonCodec().write(reading), branch.inputs().get(0).points(),
          null, through.get(key.value()), null, List.of());
      accepted.put(frame.takeoverSeq(), new Accepted(frame, event));
      append(host, branch, receipt, frame, new Identity(digest(transfer).value()));
    }
  }

  void seal(ManagedTimeHost host, Boundary head, Identity point, Cutoff proof) throws InterruptedException {
    var branch = edges.get(point).grant().branch();
    long due = proof.plannedMillis();
    if (position == target.size()) {
      while (clock.millis() < due) {
        check.run();
        Thread.sleep(Math.min(250, Math.max(1, due - clock.millis())));
      }
    }
    var receipt = receipt(head, null, proof, point);
    var at = receipt.takenAtMillis();
    long seq = position + 1L;
    var lane = new BranchTimeline.Position(branch.inputs().get(0).lane(), position, seq, false, null,
        null, null, null, at);
    var frame = new Frame(point, point, BranchTimeline.Action.CUTOFF, seq, at, null, null, List.of(),
        new Marker(seq, at, due, null), due, null, List.of(lane));
    append(host, branch, receipt, frame, new Identity(proof.proofId()));
    through.put(point, due);
    seals.put(point, target.reference(position));
  }

  private Receipt receipt(Boundary head, Transfer transfer, Cutoff cutoff, Identity key) {
    check.run();
    boolean replay = position < target.size();
    long at = replay ? WorkerPreparationCodec.read(target.input(position), Receipt.class).takenAtMillis() : clock.millis();
    if (at < last) throw new IllegalStateException("DERIVED_CLOCK_REGRESSION");
    var receipt = new Receipt(head, transfer, cutoff, seals.get(key), at);
    if (replay && !Arrays.equals(target.input(position), bytes(receipt)))
      throw new IllegalStateException("DERIVED_ORIGINAL_CONFLICT");
    last = at;
    return receipt;
  }

  private void append(ManagedTimeHost host, IngressBranch branch, Receipt receipt, Frame frame, Identity trigger) {
    if (position == target.size()) {
      target.check();
      var key = new BusinessKey(target.node.requirements().partition().keyDomain(), branch.subject());
      var item = new ResultDelivery.Trigger(branch.stream().sourceInstanceId(), 0,
          receipt.cutoff() == null ? position : frame.takeoverSeq(), trigger, branch.subject());
      var event = new PartitionScheduler.Event(position, PartitionBatch.Kind.INPUT, item, PartitionUpdate.encode(bytes(frame)));
      var result = host.apply(target.state, event);
      if (result.decision() == ManagedTimeHost.Decision.LATE) throw new IllegalStateException("DERIVED_CLOCK_REGRESSION");
      target.managed(bytes(receipt), new Calculation(key, null, trigger, List.of()), result, frame.recordedAtMillis());
    }
    // 唯有已确认原件才能进入审计统计。恢复同样回读原时刻，不能用新接管会话的墙钟覆盖它。
    var confirmed = WorkerPreparationCodec.read(target.input(position), Receipt.class);
    if (!confirmed.equals(receipt)) throw new IllegalStateException("DERIVED_ORIGINAL_CONFLICT");
    if (confirmed.cutoff() == null) {
      arrivals.computeIfAbsent(branch.subject(), ignored -> new LongSummaryStatistics()).accept(confirmed.takenAtMillis());
    } else {
      closedAt.put(branch.subject(), confirmed.takenAtMillis());
    }
    position++;
  }

  List<MeterChannel.Queue> pending(AssetBindingSnapshot assets) {
    if (position != target.size()) throw new IllegalStateException("DERIVED_ORIGINAL_CONFLICT");
    var queues = new ArrayList<MeterChannel.Queue>();
    for (var member : assets.members()) {
      var point = assets.bindings().get(member).businessPointId();
      var state = target.state.branches().get(point);
      var pending = state == null ? List.<ManagedTimeHost.Pending>of() : state.pending().values();
      Long first = null;
      for (var item : pending) {
        apply(item.frame());
        var at = item.frame().recordedAtMillis();
        if (first == null || first > at) first = at;
      }
      var times = arrivals.get(point);
      queues.add(new MeterChannel.Queue(target.part.stageId().value(), member.value(), pending.size(), first,
          times == null ? null : times.getMin(), times == null ? null : times.getMax(), closedAt.get(point)));
    }
    return queues;
  }
}
