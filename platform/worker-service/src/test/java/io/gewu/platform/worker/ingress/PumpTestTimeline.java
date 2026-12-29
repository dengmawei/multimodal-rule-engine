package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.Lane;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 测试时钟独立列出每台设备的前缀。只驱动分支算法，不联网、不签发任何运行许可。 */
public final class PumpTestTimeline {
  public record Stop(int count, long seconds, int generation) {}
  public static final List<Stop> STOPS = List.of(new Stop(24, 60, 1), new Stop(42, 105, 2),
      new Stop(48, 120, 3), new Stop(50, 135, 4));

  private final Key key;
  private final int partition;
  private final long first;
  private final long base;
  private final BranchTimeline timeline;
  private long sequence;
  private long clock;
  private long next;
  private int stopped;
  private boolean reopened;
  public final List<IngressBranch> windows;
  public final IngressBranch alarm;

  public PumpTestTimeline(AssetBindingSnapshot assets, int partition, long first, long base, long validity) {
    this(assets, partition, first, base, validity, assets.ref().groupId(), new Identity("test-timeline"));
  }

  /** 传入原计划的计数分支和运行范围。仍只有隔离测试时钟，不产生设备签章。 */
  public PumpTestTimeline(AssetBindingSnapshot assets, int partition, long first, long base, long validity,
                          Identity alarmBranch, Identity run) {
    this.partition = partition;
    this.first = first;
    this.base = base;
    next = first;
    clock = base;
    var stream = assets.stream();
    var inputs = assets.members().stream().map(member -> new IngressBranch.Input(
        new Lane(partition, assets.bindings().get(member).deviceId()), List.of(assets.template().pointCode()))).toList();
    var group = assets.ref().groupId();
    alarm = new IngressBranch(stream.ref(), alarmBranch, group, Policy.STRICT, ProgressSource.VERIFIED_MARKER,
        0, validity, inputs);
    var branches = new ArrayList<IngressBranch>();
    for (int i = 0; i < inputs.size(); i++) {
      var member = assets.members().get(i);
      branches.add(new IngressBranch(stream.ref(), member, member, Policy.TIMELY, ProgressSource.NONE,
          0, validity, List.of(inputs.get(i))));
    }
    windows = List.copyOf(branches);
    branches.add(alarm);

    key = new Key(stream, assets.ref().contentDigest(), run);
    var address = new PartitionCommit.Partition(assets.ref().spaceId(), run, new Identity("v1"),
        new Identity("read"), new Identity("p0"));
    timeline = new BranchTimeline(Subscription.timed(key, address, Map.of(partition, first),
        new Identity("test-consumer"), branches));
  }

  /** 每个物理位置只接管一遍。控制记录可能使同刻采样稍后才接管，初收和事件时间保持原值。 */
  public List<Frame> sample(SourceCatalog.RawRecord original, long received) {
    return sample(original, received, Math.max(clock, received));
  }

  private List<Frame> sample(SourceCatalog.RawRecord original, long received, long taken) {
    assertEquals(new SourceCatalog.Offset(SourceCatalog.Source.of(key.stream().ref()), partition, next),
        original.offset());
    var read = new Read(new Cursor(key, partition, next), next, original.payload(), received);
    assertTrue(taken >= clock && taken >= received);
    clock = taken;
    var candidate = timeline.data(read, ++sequence, clock);
    assertEquals(2, candidate.messages().size());
    var frames = candidate.messages().stream().map(Dispatch::frame).toList();
    for (var frame : frames) {
      assertEquals(read.report, frame.reading().report());
      assertEquals(received, frame.reading().firstReceivedAtMillis());
      assertEquals(read.source, frame.source());
      assertFalse(frame.late());
      assertFalse(frame.violatesProgress());
    }
    candidate.install().run();
    next++;
    return frames;
  }

  /** 仅重建控制前的入口时间线，保留原位置、初收和接管顺序。不能把恢复时钟写进历史报文。 */
  public List<Frame> restore(EventIngress.Taken original) {
    var member = original.frame();
    if (original.proof() != null || member.action() != Action.DATA || member.takeoverSeq() != sequence + 1
        || member.reading().report().position().position() != next)
      throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");
    var reading = member.reading();
    var raw = new SourceCatalog.RawRecord(1, reading.report().offset(),
        KafkaPointReader.decode(PartitionUpdate.decode(member.source())));
    var frames = sample(raw, reading.firstReceivedAtMillis(), member.recordedAtMillis());
    if (!frames.contains(member)) throw new IllegalStateException("INGRESS_REPORT_CONFLICT");
    return frames;
  }

  /** 仅移动测试时钟。没有截止和第二台设备的独立进度时，跨过第 60 秒不能排空队列。 */
  public void reopenAfterFirstDeadline() {
    assertEquals(24, sequence);
    assertEquals(first + 24, next);
    assertEquals(base + 55000, clock);
    assertEquals(0, stopped);
    reopened = true;
    clock = base + 61000;
    var status = timeline.status(alarm.branchId(), Map.of(partition, next));
    assertNull(status.closedThrough());
    assertTrue(status.positions().stream().allMatch(p -> p.next() == next
        && p.progressMillis() == null && p.sequence() == 0));
  }

  /** 固定表独立于报文时间与轮询结果。少一个设备、错误位置、倒退或重复都不得推动全组。 */
  public List<Frame> progress(Stop stop) {
    assertEquals(STOPS.get(stopped), stop);
    assertEquals(first + stop.count(), next);
    long through = base + stop.seconds() * 1000;
    long recorded = Math.max(clock, through + 2);
    var frames = new ArrayList<Frame>();
    for (var input : alarm.inputs()) {
      var lane = input.lane();
      var wrong = proof(lane, stop.generation(), next + 1, through);
      reject(wrong, recorded, "INGRESS_PREFIX_MISMATCH");
      reject(proof(new Lane(partition, new Identity("unknown-device")), stop.generation(), next, through),
          recorded, "INGRESS_PREFIX_MISMATCH");
      if (stopped > 0) {
        long previous = base + STOPS.get(stopped - 1).seconds() * 1000;
        reject(proof(lane, stop.generation(), next, previous - 1), recorded, "INGRESS_PROGRESS_REGRESSION");
      }
      var proof = proof(lane, stop.generation(), first + stop.count(), through);
      var frame = install(proof, recorded + frames.size());
      var status = timeline.status(alarm.branchId(), Map.of(partition, next));
      var position = status.positions().get(frames.size());
      assertEquals(lane, position.lane());
      assertEquals(next - 2 + frames.size(), position.lastOffset().longValue());
      assertEquals(stop.generation(), position.sequence());
      assertEquals(through, position.progressMillis().longValue());
      if (frames.isEmpty()) {
        assertNull(frame.marker());
        assertEquals(List.of(alarm.inputs().get(1).lane()), status.blocking());
        if (stopped == 0) assertNull(frame.closedThrough());
        else assertEquals(base + STOPS.get(stopped - 1).seconds() * 1000, frame.closedThrough().longValue());
      } else {
        assertEquals(through, frame.marker().progressMillis().longValue());
        assertEquals(through, frame.closedThrough().longValue());
        assertTrue(frame.positions().stream().allMatch(p -> p.next() == next && p.progressMillis() == through));
      }
      reject(proof, clock, "INGRESS_CONTROL_ORDER");
      frames.add(frame);
    }
    assertEquals(2, frames.size());
    stopped++;
    return frames;
  }

  private Control proof(Lane lane, int generation, long prefix, long through) {
    return new Control(alarm.stream(), Action.PROGRESS, List.of(new Proof(lane, generation, prefix, through)),
        null, null, null);
  }

  public Frame cutoff(Stop stop, Identity member) {
    assertEquals(STOPS.get(stopped - 1), stop);
    assertTrue(stop.count() == 24 || stop.count() == 48);
    long end = base + stop.seconds() * 1000;
    var control = new Control(alarm.stream(), Action.CUTOFF, List.of(), member, end, end + 4);
    reject(control, end + 3, "INGRESS_CUTOFF_ORDER");
    long recorded = Math.max(clock, end + 7);
    var frame = install(control, recorded);
    assertEquals(end, frame.closedThrough().longValue());
    assertEquals(end + 4, frame.marker().cutoffMillis().longValue());
    assertEquals(reopened && stop.count() == 24 ? base + 61001 : end + 7, frame.recordedAtMillis());
    reject(control, clock, "INGRESS_CUTOFF_ORDER");
    return frame;
  }

  private Candidate candidate(Control control, long recorded) {
    return timeline.control(control, sequence + 1, recorded, Map.of(partition, next));
  }

  private void reject(Control control, long recorded, String code) {
    var branch = control.action() == Action.CUTOFF ? control.branchId() : alarm.branchId();
    var before = timeline.status(branch, Map.of(partition, next));
    assertEquals(code, assertThrows(IllegalStateException.class, () -> candidate(control, recorded)).getMessage());
    assertEquals(before, timeline.status(branch, Map.of(partition, next)));
  }

  private Frame install(Control control, long recorded) {
    assertTrue(recorded >= clock);
    var candidate = candidate(control, recorded);
    assertEquals(1, candidate.messages().size());
    candidate.install().run();
    sequence++;
    clock = recorded;
    return candidate.messages().get(0).frame();
  }
}
