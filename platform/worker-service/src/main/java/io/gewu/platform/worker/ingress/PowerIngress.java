package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.IsolationLevel;
import org.apache.kafka.common.TopicPartition;

/** 功率来源每台设备独立推进。持久原批确认后才安装位置，回读只重建接管时间线。 */
public final class PowerIngress implements AutoCloseable {
  public record Taken(PackageDigest dispatch, Frame frame, Mark proof) {}
  public record Step(Taken input, Runnable install) {}

  private final Start start;
  private final PackageDigest dispatch;
  private final Subscription plan;
  private final BranchTimeline timeline;
  private final int partition;
  private final Runnable check;
  private long next;
  private int marks;
  private SharedKafkaReader reader;

  public PowerIngress(Reserve request, Start start, PowerSource source, Runnable check) {
    this.start = start;
    this.check = check;
    this.dispatch = start.digest();
    var route = start.route();
    next = route.startOffset();
    partition = route.sourcePartition();
    var origin = start.writers().get(0).origin().partition();
    var key = new SharedIngress.Key(source.stream(), request.ref().contentDigest(), origin.runScope());
    var address = new PartitionCommit.Partition(origin.spaceId(), origin.runScope(), origin.version(),
        PowerPlan.SOURCE, origin.partitionId());
    plan = Subscription.timed(key, address, Map.of(partition, next), PowerPlan.INTEGRAL,
        source.branches(request.command().plan(), partition));
    timeline = new BranchTimeline(plan);
  }

  public Subscription subscription() { return plan; }
  public boolean complete() { return next == start.route().nextOffset() && marks == start.marks().size(); }
  private Cursor cursor() { return new Cursor(plan.key(), partition, next); }
  private Mark marker() {
    if (marks == start.marks().size()) return null;
    var mark = start.marks().get(marks);
    if (mark.nextOffset() < next) throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    return mark.nextOffset() == next ? mark : null;
  }

  public Step take(Map<String, Object> kafka, long sequence) {
    check.run();
    if (marker() != null) return build(null, sequence, System.currentTimeMillis());
    if (reader == null) {
      requireRange(kafka);
      reader = new SharedKafkaReader(kafka, start.route().sourceTopic(), plan.key(), 1 << 20,
          SharedKafkaReader.FirstReceipt.platformAppendTime());
    }
    while (true) {
      var data = reader.poll(cursor(), check, Duration.ofMillis(200));
      if (data.isPresent()) return build(data.get(), sequence, System.currentTimeMillis());
    }
  }

  /** 仅为尚未接管的区间查实际可读边界。不能边等来源补齐边提交半份派发，已归档的查询不回源。 */
  private void requireRange(Map<String, Object> kafka) {
    var route = start.route();
    var topic = new TopicPartition(route.sourceTopic(), partition);
    try (var admin = Admin.create(kafka)) {
      if (!plan.key().stream().ref().sourceInstanceId().equals(KafkaPointReader.sourceIdentity(admin, topic.topic())))
        throw new IllegalStateException("SOURCE_INSTANCE_CHANGED");
      var options = new ListOffsetsOptions(IsolationLevel.READ_COMMITTED);
      long begin = admin.listOffsets(Map.of(topic, OffsetSpec.earliest()), options)
          .partitionResult(topic).get(10, TimeUnit.SECONDS).offset();
      long end = admin.listOffsets(Map.of(topic, OffsetSpec.latest()), options)
          .partitionResult(topic).get(10, TimeUnit.SECONDS).offset();
      if (begin < 0 || begin > next || end < route.nextOffset())
        throw new IllegalStateException("POWER_SOURCE_RANGE_UNAVAILABLE");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("SOURCE_LOOKUP_FAILED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("SOURCE_LOOKUP_FAILED", failure);
    }
  }

  private Step build(Read data, long sequence, long at) {
    var mark = marker();
    Candidate candidate;
    if (mark != null && data == null) {
      var lane = new IngressBranch.Lane(partition, new Identity(mark.device()));
      var positions = timeline.status(new Identity(mark.member()), Map.of(partition, next)).positions();
      var position = positions.stream().filter(p -> p.lane().equals(lane)).findFirst().orElseThrow();
      if (position.lastOffset() == null || position.lastOffset() >= next)
        throw new SecurityException("INGRESS_PREFIX_MISMATCH");
      var proof = new Proof(lane, Math.incrementExact(position.sequence()), next, mark.throughMillis());
      var control = new Control(plan.key().stream().ref(), Action.PROGRESS, List.of(proof), null, null, null);
      candidate = timeline.control(control, sequence, at, Map.of(partition, next));
    } else {
      if (data == null || mark != null || data.offset() < next || data.offset() >= start.route().nextOffset()
          || marks < start.marks().size() && data.offset() >= start.marks().get(marks).nextOffset())
        throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
      candidate = timeline.data(data, sequence, at);
    }

    if (candidate.messages().size() != 1) throw new SecurityException("INGRESS_ROUTE_VIOLATION");
    var frame = candidate.messages().get(0).frame();
    if (mark != null && (!frame.subject().value().equals(mark.member()) || frame.marker() == null))
      throw new SecurityException("MARKER_DEVICE_MISMATCH");
    return new Step(new Taken(dispatch, frame, mark), () -> {
      candidate.install().run();
      if (mark != null) marks++;
      else next = Math.incrementExact(data.offset());
    });
  }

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
      var pos = status.positions().get(0);
      return new SamplingChannel.Lane(branch.branchId().value(), partition, pos.lane().device().value(), next,
          pos.firstReceivedAtMillis(), pos.progressMillis(), pos.idle(), status.blocking().contains(pos.lane()));
    }).toList();
  }

  @Override public void close() { if (reader != null) reader.close(); }
}
