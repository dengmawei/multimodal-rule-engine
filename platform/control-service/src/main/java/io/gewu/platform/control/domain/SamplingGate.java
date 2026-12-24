package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.*;

/** 同一会话整图装配，每个阶段一个初始分区。仅控制库当前规则头中的完整许可集可用于执行。 */
public record SamplingGate(String commandId, WorkerPreparation.IdentityProof host,
                           InitialUnitPreparation.Ready ready, List<Permit> permits, long validUntilMillis) {
  public SamplingGate {
    permits = List.copyOf(permits);
    if (permits.isEmpty()) throw new IllegalArgumentException("PARTITIONS_INCOMPLETE");
  }

  public static WorkerPreparation.Command command(Scope scope, Material run,
      WorkerPreparation.IdentityProof host, String id) {
    return run.row(scope).workerCommand(id, host.workerId(), host.sessionId(), run.references());
  }

  public static SamplingGate issue(State next, WorkerPreparation.Command command,
      WorkerPreparation.IdentityProof host, InitialUnitPreparation.Ready proof, long until) {
    var layout = InitialUnitPreparation.Layout.from(command);
    // 回执摘要覆盖每个 Unit、会话、连接和顺序。缺一个分区也不能建立运行门。
    proof.require(command, layout);
    if (next.status() != Status.RUNNING || !next.worker().equals(host.workerId())
        || !next.session().equals(host.sessionId())
        || !command.equals(command(next.scope(), next.run(), host, command.commandId())))
      throw new RunStartException("WORKER_SESSION_CHANGED", 409);

    var permits = new ArrayList<Permit>();
    for (var unit : layout.units()) {
      var key = new Partition(new Identity(next.scope().space()), new Identity(next.operation()),
          new Identity(next.run().version()), new Identity(unit.stageId()), new Identity(unit.unitId()));
      permits.add(new Permit(key, next.epoch(), new Identity("permit-" + UUID.randomUUID())));
    }
    return new SamplingGate(command.commandId(), host, proof, permits, until);
  }

  public void require(WorkerPreparation.IdentityProof current, Permit permit, long now) {
    if (now >= validUntilMillis || !host.equals(current) || !permits.contains(permit))
      throw new RunStartException("EXECUTION_PERMIT_REVOKED", 403);
  }
}
