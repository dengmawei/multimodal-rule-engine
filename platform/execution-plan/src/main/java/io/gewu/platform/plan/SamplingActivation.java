package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 原装配完整就绪后才可独立安装的分区许可。回执绑定整个许可集，不能按个数或单个分区确认。 */
public record SamplingActivation(IdentityProof host, InitialUnitPreparation.Ready ready,
                                 List<Permit> permits, long validUntilMillis, List<Output> outputs) {
  /** 资产侧核实的实际写点只交给所属输出阶段，影响点按原计划顺序固定以便比对重放。 */
  public record Output(Identity stage, Identity node, Identity target, Revision binding,
                       BusinessPointKey point, String field, List<BusinessPointKey> upstream) {
    public Output {
      List.of(stage, node, target, binding, point);
      new Identity(field);
      upstream = List.copyOf(upstream);
      if (upstream.isEmpty() || upstream.stream().anyMatch(key -> !key.spaceId().equals(point.spaceId())))
        throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
    }
  }

  public SamplingActivation {
    permits = List.copyOf(permits);
    outputs = List.copyOf(outputs);
    if (permits.isEmpty() || validUntilMillis < 1 || !host.sessionId().equals(ready.sessionId()))
      throw new IllegalArgumentException("PARTITIONS_INCOMPLETE");
  }

  public record Ack(String commandId, String sessionId, String digest) {}

  public Ack ack() {
    var body = WorkerPreparationCodec.write(this).getBytes(StandardCharsets.UTF_8);
    return new Ack(ready.commandId(), host.sessionId(), PackageDigest.ofBytes(body).value());
  }

  public void verify(Command command, InitialUnitPreparation.Layout layout, long now) {
    ready.require(command, layout);
    if (!host.workerId().equals(command.workerId()) || !host.sessionId().equals(command.sessionId())
        || now >= validUntilMillis || command.selectedStageId() != null || !SamplingPlan.uses(command.plan()))
      throw new IllegalArgumentException("ACTIVATION_DENIED");

    var expected = new HashMap<String, String>();
    for (var unit : layout.units()) expected.put(unit.unitId(), unit.stageId());
    var ids = new HashSet<Identity>();
    for (var permit : permits) {
      var key = permit.partition();
      if (!key.spaceId().value().equals(command.spaceId()) || !key.runScope().value().equals(command.runScope())
          || !key.version().value().equals("V" + command.graphRevision())
          || !key.stageId().value().equals(expected.remove(key.partitionId().value()))
          || permit.ownerEpoch() != permits.get(0).ownerEpoch() || !ids.add(permit.permitId()))
        throw new IllegalArgumentException("PARTITION_PERMIT_MISMATCH");
    }
    if (!expected.isEmpty()) throw new IllegalArgumentException("PARTITIONS_INCOMPLETE");

    var targets = new HashMap<String, SamplingPlan.Node>();
    for (var node : SamplingPlan.compile(command.plan()).nodes())
      if (node.writes().stream().anyMatch(write -> "point.write".equals(write.action()))) targets.put(node.nodeId(), node);
    var seen = new HashSet<BusinessPointKey>();
    var covered = new HashSet<String>();
    for (var output : outputs) {
      var node = targets.get(output.node.value());
      if (node == null || !node.stageId().equals(output.stage.value())
          || !command.spaceId().equals(output.point.spaceId().value()) || !seen.add(output.point)
          || !node.writes().get(0).resourceId().equals(output.target.value())
          || !node.writes().get(0).bindingRevision().equals(output.binding.value()))
        throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
      covered.add(node.nodeId());
    }
    if (!covered.equals(targets.keySet())) throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
  }
}
