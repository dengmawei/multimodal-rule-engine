package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.ingress.BranchTimeline.Action.*;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.Objects;

/** 入口已核实来源授权和证明；消费前再核对冻结依赖、分支切点和原报引用，禁止把其他键的进度带入。 */
final class ManagedIngressChecks {
  private ManagedIngressChecks() {}

  static void require(Route route, BranchState previous, Trigger trigger, Frame frame) {
    var branch = route.branch();
    if (frame.takeoverSeq() <= previous.sequence() || !branch.subject().equals(frame.subject())
        || !trigger.groupId().equals(frame.subject())
        || !branch.stream().sourceInstanceId().equals(trigger.sourceInstance()))
      throw new IllegalArgumentException("MANAGED_INGRESS_ORDER");

    if (frame.action() == DATA) {
      var reading = frame.reading();
      var report = reading.report();
      var source = report.position();
      var lane = new IngressBranch.Lane(source.partition(), report.deviceId());
      if (!branch.stream().equals(source.stream()) || !branch.branchId().equals(reading.branchId())
          || !branch.inputs().contains(new IngressBranch.Input(lane, frame.points()))
          || !report.points().containsAll(frame.points()) || trigger.sourcePartition() != source.partition()
          || trigger.offset() != source.position() || reading.takeoverSeq() != frame.takeoverSeq()
          || reading.validForMillis() != branch.validForMillis() || reading.takenAtMillis() != frame.recordedAtMillis()
          || !report.payloadDigest().equals(PackageDigest.ofBytes(PartitionUpdate.decode(frame.source())))
          || frame.marker() != null || !frame.positions().isEmpty()
          || !Objects.equals(previous.closedThrough(), frame.closedThrough()))
        throw new IllegalArgumentException("MANAGED_READING_MISMATCH");
      return;
    }

    if (frame.action() == null || frame.readingJson() != null || frame.source() != null || !frame.points().isEmpty()
        || frame.positions().size() != branch.inputs().size() || trigger.offset() != frame.takeoverSeq()
        || route.strict() && frame.action() == CUTOFF || !route.strict() && frame.action() == PROGRESS)
      throw new IllegalArgumentException("MANAGED_CONTROL_MISMATCH");

    Long minimum = null;
    boolean waiting = false;
    for (int i = 0; i < frame.positions().size(); i++) {
      var position = frame.positions().get(i);
      if (!position.lane().equals(branch.inputs().get(i).lane()))
        throw new IllegalArgumentException("MANAGED_LANE_MISMATCH");
      if (position.idle()) continue;
      if (position.progressMillis() == null) waiting = true;
      else if (minimum == null || minimum > position.progressMillis()) minimum = position.progressMillis();
    }

    // 全空闲或有必要来源未初始化时，保留原进度。恢复时较小的来源进度不能使分支倒退。
    var prior = previous.closedThrough();
    var marker = frame.marker();
    boolean advances = route.strict() ? !waiting && minimum != null && (prior == null || minimum > prior)
        : frame.action() == CUTOFF;
    if (!advances) {
      if (marker != null || !Objects.equals(prior, frame.closedThrough()))
        throw new IllegalArgumentException("MANAGED_PROGRESS_UNPROVEN");
      return;
    }

    var through = frame.closedThrough();
    if (marker == null || through == null || prior != null && through <= prior
        || marker.takeoverSeq() != frame.takeoverSeq() || marker.recordedAtMillis() != frame.recordedAtMillis()
        || (route.strict() ? !through.equals(minimum) || !through.equals(marker.progressMillis())
            : marker.cutoffMillis() == null || marker.cutoffMillis() < through))
      throw new IllegalArgumentException("MANAGED_MARKER_MISMATCH");
  }
}
