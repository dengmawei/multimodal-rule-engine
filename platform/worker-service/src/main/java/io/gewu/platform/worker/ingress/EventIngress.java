package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;

/** 每个成员独占一条时间线。只按已签发的前缀和计划时刻插入截止，空轮询不推进任何分支。 */
public final class EventIngress implements AutoCloseable {
  public record Taken(Frame frame, Mark proof) {}
  public record Step(Taken input, Runnable install) {}

  private final Start start;
  private final int partition;
  private final Subscription plan;
  private final BranchTimeline timeline;
  private final SharedKafkaReader reader;
  private final Runnable check;
  private long next;
  private int marks;

  public EventIngress(Map<String, Object> kafka, AssetBindingSnapshot assets, RuntimeCommit.Partition source,
                      Start start, Runnable check) {
    var storage = start.storage();
    this.start = start;
    this.check = check;
    partition = storage.sourcePartition();
    next = storage.startOffset();
    var stream = assets.stream();
    var expected = "kafka." + storage.clusterId() + "." + start.sourceTopicId();
    if (!expected.equals(stream.ref().sourceInstanceId().value())
        || !Set.copyOf(assets.members()).equals(new HashSet<>(start.marks().stream()
            .map(m -> new Identity(m.member())).toList()))) throw new SecurityException("INGRESS_SCOPE_MISMATCH");

    var branches = assets.members().stream().map(member -> {
      var lane = new IngressBranch.Lane(partition, assets.bindings().get(member).deviceId());
      return new IngressBranch(stream.ref(), member, member, Policy.TIMELY, ProgressSource.NONE, 0,
          storage.validMillis(), List.of(new IngressBranch.Input(lane, List.of(assets.template().pointCode()))));
    }).toList();
    var key = new SharedIngress.Key(stream, assets.ref().contentDigest(), source.runScope());
    var address = new PartitionCommit.Partition(source.spaceId(), source.runScope(), source.version(),
        new Identity("event-ingress"), source.partitionId());
    plan = Subscription.timed(key, address, Map.of(partition, next), source.stageId(), branches);
    timeline = new BranchTimeline(plan);
    check.run();
    reader = new SharedKafkaReader(kafka, storage.sourceTopic(), key, 1 << 20,
        SharedKafkaReader.FirstReceipt.platformAppendTime());
  }

  public List<IngressBranch> branches() { return plan.branches(); }
  public long next() { return next; }
  public boolean complete() { return next == start.nextOffset() && marks == start.marks().size(); }

  /** 只有前段全部证明随原输入提交后才到达续段。恢复时由原件重建同一游标。 */
  public boolean atContinuation() {
    return start.continueAt() != null && next == start.continueAt() && cutoff() == null;
  }

  private Cursor cursor() { return new Cursor(plan.key(), partition, next); }
  private Mark cutoff() {
    if (marks == start.marks().size()) return null;
    var mark = start.marks().get(marks);
    if (mark.nextOffset() < next) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    return mark.nextOffset() == next ? mark : null;
  }

  public Step take(long sequence) throws InterruptedException {
    check.run();
    var proof = cutoff();
    if (proof != null) {
      // 截止调度不依赖下一条业务报文。等待中定期核权，到时重新核实本次派发。
      while (true) {
        long left = proof.plannedMillis() - System.currentTimeMillis();
        if (left <= 0) break;
        Thread.sleep(Math.min(250, left));
        check.run();
      }
      return build(null, sequence, System.currentTimeMillis());
    }
    while (true) {
      var data = reader.poll(cursor(), check, Duration.ofMillis(200));
      if (data.isPresent()) return build(data.get(), sequence, System.currentTimeMillis());
    }
  }

  private Step build(Read data, long sequence, long takenAt) {
    var proof = cutoff();
    Candidate candidate;
    if (proof != null && data == null) {
      var control = new Control(plan.key().stream().ref(), Action.CUTOFF, List.of(),
          new Identity(proof.member()), proof.throughMillis(), proof.plannedMillis());
      candidate = timeline.control(control, sequence, takenAt, Map.of(partition, next));
    } else {
      if (data == null || proof != null || data.offset() != next || next >= start.nextOffset())
        throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
      candidate = timeline.data(data, sequence, takenAt);
    }

    if (candidate.messages().size() != 1) throw new IllegalStateException("INGRESS_ROUTE_VIOLATION");
    var input = new Taken(candidate.messages().get(0).frame(), proof);
    return new Step(input, () -> {
      candidate.install().run();
      if (proof != null) marks++;
      else next++;
    });
  }

  /** 从已确认输入原件重建分支，保持初收、接管和截止原时刻，拒绝新签发改写已提交前缀。 */
  public void restore(Taken original, long sequence) {
    var frame = original.frame();
    var data = frame.action() == Action.DATA ? new Read(cursor(), frame.reading().report().position().position(),
        KafkaPointReader.decode(PartitionUpdate.decode(frame.source())), frame.reading().firstReceivedAtMillis()) : null;
    var step = build(data, sequence, frame.recordedAtMillis());
    if (!step.input().equals(original)) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    step.install().run();
  }

  public List<SamplingChannel.Lane> lanes() {
    return plan.branches().stream().map(branch -> {
      var status = timeline.status(branch.branchId(), Map.of(partition, next));
      var position = status.positions().get(0);
      return new SamplingChannel.Lane(branch.branchId().value(), partition, position.lane().device().value(), next,
          position.firstReceivedAtMillis(), position.progressMillis(), position.idle(),
          status.blocking().contains(position.lane()));
    }).toList();
  }

  @Override public void close() { reader.close(); }
}
