package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.AlarmChannel.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;

/** 同一机组的各设备独立证明 Kafka 前缀。只有全员最小进度推进才能向下游交接，轮询为空时只核权。 */
public final class AlarmIngress implements AutoCloseable {
  public record Taken(Frame frame, Mark proof) {}
  public record Step(Taken input, Runnable install) {}

  private final Start start;
  private final Map<Identity, String> members = new HashMap<>();
  private final int partition;
  private final Subscription plan;
  private final BranchTimeline timeline;
  private final SharedKafkaReader reader;
  private final Runnable check;
  private long next;
  private int marks;

  public AlarmIngress(Map<String, Object> kafka, AssetBindingSnapshot assets, RuntimeCommit.Partition source,
                      Start start, Identity branch, Runnable check) {
    var storage = start.storage();
    this.start = start;
    this.check = check;
    partition = storage.sourcePartition();
    next = storage.startOffset();
    var stream = assets.stream();
    start.requireSource(assets);
    var lanes = assets.members().stream().map(member -> {
      var lane = new IngressBranch.Lane(partition, assets.bindings().get(member).deviceId());
      members.put(lane.device(), member.value());
      return new IngressBranch.Input(lane, List.of(assets.template().pointCode()));
    }).toList();
    var group = new IngressBranch(stream.ref(), branch, assets.ref().groupId(), Policy.STRICT,
        ProgressSource.VERIFIED_MARKER, 0, storage.validMillis(), lanes);
    var key = new SharedIngress.Key(stream, assets.ref().contentDigest(), source.runScope());
    var address = new PartitionCommit.Partition(source.spaceId(), source.runScope(), source.version(),
        new Identity("event-ingress"), source.partitionId());
    plan = Subscription.timed(key, address, Map.of(partition, next), source.stageId(), List.of(group));
    timeline = new BranchTimeline(plan);
    check.run();
    reader = new SharedKafkaReader(kafka, storage.sourceTopic(), key, 1 << 20,
        SharedKafkaReader.FirstReceipt.platformAppendTime());
  }

  public IngressBranch branch() { return plan.branches().get(0); }
  public long next() { return next; }
  public boolean complete() { return next == start.nextOffset() && marks == start.marks().size(); }

  /** 只有前段全部证明随原输入提交后才到达续段。恢复时由原件重建同一游标。 */
  public boolean atContinuation() {
    return start.continueAt() != null && next == start.continueAt() && marker() == null;
  }

  private Cursor cursor() { return new Cursor(plan.key(), partition, next); }
  private Mark marker() {
    if (marks == start.marks().size()) return null;
    var mark = start.marks().get(marks);
    if (mark.nextOffset() < next) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    return mark.nextOffset() == next ? mark : null;
  }

  public Step take(long sequence) throws InterruptedException {
    check.run();
    if (marker() != null) return build(null, sequence, System.currentTimeMillis());
    while (true) {
      var data = reader.poll(cursor(), check, Duration.ofMillis(200));
      if (data.isPresent()) return build(data.get(), sequence, System.currentTimeMillis());
    }
  }

  private Step build(Read data, long sequence, long takenAt) {
    var proof = marker();
    Candidate candidate;
    if (proof != null && data == null) {
      var lane = new IngressBranch.Lane(partition, new Identity(proof.device()));
      var positions = status().positions();
      var position = positions.stream().filter(p -> p.lane().equals(lane)).findFirst().orElseThrow();
      if (position.lastOffset() == null || position.lastOffset() >= proof.nextOffset()
          || proof.nextOffset() != next) throw new SecurityException("INGRESS_PREFIX_MISMATCH");
      var evidence = new Proof(lane, Math.incrementExact(position.sequence()), next, proof.throughMillis());
      var control = new Control(plan.key().stream().ref(), Action.PROGRESS, List.of(evidence), null, null, null);
      candidate = timeline.control(control, sequence, takenAt, Map.of(partition, next));
    } else {
      if (data == null || proof != null || data.offset() < next || data.offset() >= start.nextOffset()
          || marks < start.marks().size() && data.offset() >= start.marks().get(marks).nextOffset())
        throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
      candidate = timeline.data(data, sequence, takenAt);
    }

    if (candidate.messages().size() != 1) throw new IllegalStateException("INGRESS_ROUTE_VIOLATION");
    var input = new Taken(candidate.messages().get(0).frame(), proof);
    return new Step(input, () -> {
      candidate.install().run();
      if (proof != null) marks++;
      else next = Math.incrementExact(data.offset());
    });
  }

  /** 从已确认输入原件重建分支，保持初收、接管和证明原时刻，拒绝新签发改写已提交前缀。 */
  public void restore(Taken original, long sequence) {
    var frame = original.frame();
    var data = frame.action() == Action.DATA ? new Read(cursor(), frame.reading().report().position().position(),
        KafkaPointReader.decode(PartitionUpdate.decode(frame.source())), frame.reading().firstReceivedAtMillis()) : null;
    var step = build(data, sequence, frame.recordedAtMillis());
    if (!step.input().equals(original)) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    step.install().run();
  }

  private Status status() { return timeline.status(branch().branchId(), Map.of(partition, next)); }

  public List<SamplingChannel.Lane> lanes() {
    var status = status();
    // 同步到同一签发终点即无阻塞。设备进度有差距时仍须标出阻挡下一次推进的成员。
    var aligned = complete() && status.positions().stream().map(Position::progressMillis).distinct().count() == 1;
    return status.positions().stream().map(p -> new SamplingChannel.Lane(members.get(p.lane().device()), partition,
        p.lane().device().value(), p.next(), p.firstReceivedAtMillis(), p.progressMillis(), p.idle(),
        !aligned && status.blocking().contains(p.lane()))).toList();
  }

  @Override public void close() { reader.close(); }
}
