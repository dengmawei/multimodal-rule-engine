package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.MeterChannel.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;

/** 每个业务测点独占一条严格时间线。同一来源位置先接管标记，再处理两个报告各自的截止。 */
public final class MeterIngress implements AutoCloseable {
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
  private int cutoffs;

  public MeterIngress(Map<String, Object> kafka, AssetBindingSnapshot assets, RuntimeCommit.Partition source,
                      Start start, Runnable check) {
    var storage = start.storage();
    this.start = start;
    this.check = check;
    partition = storage.sourcePartition();
    next = storage.startOffset();
    var stream = assets.stream();
    start.requireSource(assets);
    var branches = assets.members().stream().map(member -> {
      var binding = assets.bindings().get(member);
      var point = binding.businessPointId();
      if (members.put(binding.deviceId(), member.value()) != null)
        throw new IllegalArgumentException("METER_DEVICE_AMBIGUOUS");
      var input = new IngressBranch.Input(new IngressBranch.Lane(partition, binding.deviceId()),
          stream.fields().stream().map(DataStreamContract.PointField::pointCode).toList());
      return new IngressBranch(stream.ref(), point, point, Policy.STRICT, ProgressSource.VERIFIED_MARKER,
          0, storage.validMillis(), List.of(input));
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
  public boolean complete() { return next == start.nextOffset() && marks == start.marks().size() && cutoffs == start.cutoffs().size(); }

  private Cursor cursor() { return new Cursor(plan.key(), partition, next); }
  private Mark marker() {
    if (marks == start.marks().size()) return null;
    var mark = start.marks().get(marks);
    if (mark.nextOffset() < next) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    return mark.nextOffset() == next ? mark : null;
  }

  public Cutoff cutoff() {
    if (marker() != null || cutoffs == start.cutoffs().size()) return null;
    var proof = start.cutoffs().get(cutoffs);
    if (proof.nextOffset() < next) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    return proof.nextOffset() == next ? proof : null;
  }

  public void sealed(Cutoff proof) {
    if (!proof.equals(cutoff())) throw new IllegalStateException("METER_CUTOFF_MISMATCH");
    cutoffs++;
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
      var position = branches().stream().map(b -> status(b).positions().get(0))
          .filter(p -> p.lane().equals(lane)).findFirst().orElseThrow();
      if (position.lastOffset() == null || position.lastOffset() >= proof.nextOffset()
          || proof.nextOffset() != next) throw new SecurityException("INGRESS_PREFIX_MISMATCH");
      var evidence = new Proof(lane, Math.incrementExact(position.sequence()), next, proof.throughMillis());
      var control = new Control(plan.key().stream().ref(), Action.PROGRESS, List.of(evidence), null, null, null);
      candidate = timeline.control(control, sequence, takenAt, Map.of(partition, next));
    } else {
      if (data == null || proof != null || data.offset() < next || data.offset() >= start.nextOffset()
          || marks < start.marks().size() && data.offset() >= start.marks().get(marks).nextOffset()
          || cutoffs < start.cutoffs().size() && data.offset() >= start.cutoffs().get(cutoffs).nextOffset())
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

  private Status status(IngressBranch b) { return timeline.status(b.branchId(), Map.of(partition, next)); }

  public List<SamplingChannel.Lane> lanes() {
    return branches().stream().map(b -> {
      var p = status(b).positions().get(0);
      return new SamplingChannel.Lane(members.get(p.lane().device()), partition, p.lane().device().value(),
          p.next(), p.firstReceivedAtMillis(), p.progressMillis(), p.idle(), p.progressMillis() == null);
    }).toList();
  }

  @Override public void close() { reader.close(); }
}
