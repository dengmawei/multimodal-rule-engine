package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.util.*;

/** 专项在内存中确认单次交接。真实分支时间线负责产生接管帧和进度证明，未连接日志。 */
public final class WindowIngress {
  private final Subscription plan;
  private final BranchTimeline timeline;
  private final int partition;
  private final Map<IngressBranch.Lane, Long> proofs = new HashMap<>();
  private long next;
  private long position;
  private long sequence;

  public WindowIngress(DataStreamContract stream, int partition, List<IngressBranch> branches) {
    this.partition = partition;
    var source = new PartitionCommit.Partition(stream.ref().spaceId(), new Identity("run"), new Identity("v2"),
        new Identity("ingress"), new Identity("read"));
    plan = Subscription.timed(new Key(stream, PackageDigest.ofBytes(new byte[0]), new Identity("live")),
        source, Map.of(partition, 0L), new Identity("window"), branches);
    timeline = new BranchTimeline(plan);
  }

  public Event sample(long at, long offset, String raw) {
    var read = new Read(new Cursor(plan.key(), partition, next), offset, raw, at);
    var message = timeline.data(read, ++sequence, at);
    next = offset + 1;
    return accept(message, offset);
  }

  public Event close(IngressBranch branch, long at, long end) {
    var ref = plan.key().stream().ref();
    // 进度证明按物理分区和设备独立连续编号，不能复用混合接管序号。
    var lane = branch.inputs().get(0).lane();
    long proof = proofs.getOrDefault(lane, 0L) + 1;
    var control = branch.policy() == RuntimeWindow.Policy.TIMELY
        ? new Control(ref, Action.CUTOFF, List.of(), branch.branchId(), end, end)
        : new Control(ref, Action.PROGRESS, List.of(new Proof(lane, proof, next, end)), null, null, null);
    var event = accept(timeline.control(control, ++sequence, at, Map.of(partition, next)), sequence);
    if (control.action() == Action.PROGRESS) proofs.put(lane, proof);
    return event;
  }

  private Event accept(Candidate candidate, long offset) {
    if (candidate.messages().size() != 1) throw new AssertionError();
    var frame = candidate.messages().get(0).frame();
    var trigger = new Trigger(plan.key().stream().ref().sourceInstanceId(), partition, offset,
        new Identity("input-" + sequence), frame.subject());
    candidate.install().run();
    return new Event(position++, PartitionBatch.Kind.INPUT, trigger, BranchTimeline.encode(frame));
  }
}
