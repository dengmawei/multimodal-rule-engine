package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.control.domain.UnitMigration;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.Map;

/** 协调阶段副本的实际准备和关闭。传输按可信部署配置寻址，持久责任中的会话不会随发现结果改变。 */
public final class StageReplicaDriver {
  private final RunStartStore store;
  private final Map<String, WorkerPreparationAuthority> workers;

  public StageReplicaDriver(RunStartStore store, Map<String, WorkerPreparationAuthority> workers) {
    this.store = store;
    this.workers = Map.copyOf(workers);
  }

  public StageReplica prepare(Actor actor, Row run, String placementId, Identity stageId, String workerId) {
    StageReplica replica;
    try {
      replica = store.readStageReplica(actor, run, placementId);
    } catch (RunStartException missing) {
      if (!"STAGE_REPLICA_NOT_FOUND".equals(missing.code())) throw missing;
      var proof = worker(workerId).identity();
      if (!workerId.equals(proof.workerId())) throw new RunStartException("STAGE_WORKER_IDENTITY_MISMATCH", 409);
      replica = store.reserveStageReplica(actor, run, placementId, stageId, proof);
    }
    if (!stageId.value().equals(replica.stageId()) || !workerId.equals(replica.workerId())) {
      throw new RunStartException("STAGE_REPLICA_REQUEST_CONFLICT", 409);
    }
    if (replica.state() == StageReplica.State.READY) return replica;
    if (replica.state() != StageReplica.State.PREPARING) throw new RunStartException("STAGE_REPLICA_PREPARATION_STALE", 409);

    var target = worker(replica.workerId());
    var command = wire(actor, run, replica);
    // 远端超时后查询原命令，只有目标确认不存在时才重新提交同一份准备意图。
    var receipt = target.query(command);
    if (receipt == null) receipt = target.prepare(command);
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state())) {
      throw new RunStartException("STAGE_REPLICA_PREPARATION_NOT_READY", 409);
    }

    var ready = target.prepareUnits(command);
    return store.recordStageReplicaReady(actor, run, placementId, ready);
  }

  public StageReplica close(Actor actor, Row run, String placementId) {
    var replica = store.beginStageReplicaDrain(actor, run, placementId);
    if (replica.state() == StageReplica.State.CLOSED) return replica;

    var command = wire(actor, run, replica);
    var proof = worker(replica.workerId()).close(command);
    return store.recordStageReplicaClosed(actor, run, placementId, proof);
  }

  /** 运行引用释放前关闭当前批次。未知的关闭结果由原副本保管，调用方继续持有运行引用。 */
  public boolean closeBatch(Actor actor, Row run, int limit) {
    for (var replica : store.openStageReplicas(actor, run, limit)) {
      close(actor, run, replica.placementId());
    }
    return store.openStageReplicas(actor, run, 1).isEmpty();
  }

  ExecutionFrame executeTime(Actor actor, Row run, Assignment owner, TimeExecutionWork work) {
    var replica = store.stageReplicaForUnit(actor, run, owner);
    var dispatch = new TimeExecutionWork.Dispatch(replica.commandId(), replica.sessionId(), replica.commandDigest(),
        replica.layoutDigest(), work);
    return worker(replica.workerId()).executeTime(dispatch);
  }

  private TimeUnitPreparation.Ready installConfirmed(Row run, StageReplica replica, TimeUnitPreparation.Copy copy) {
    var source = copy.source();
    if (replica.state() != StageReplica.State.READY || !replica.stageId().equals(source.stageId().value())
        || !run.runId().equals(source.runId().value()) || !run.runScope().equals(source.runScope().value())
        || !run.runSpecFingerprint().equals(source.runSpecFingerprint().value())) {
      throw new RunStartException("STAGE_REPLICA_NOT_READY", 409);
    }
    var request = new TimeUnitPreparation.Dispatch(replica.commandId(), replica.sessionId(), replica.commandDigest(),
        replica.layoutDigest(), copy);
    return worker(replica.workerId()).installTimeUnit(request);
  }

  /** 每次推进一个有界批次。若回执丢失，下一次仍按持久前沿重发这一批，目标以摘要判重。 */
  public UnitMigration copyUnit(Actor actor, Row run, String migrationId) {
    var step = store.nextUnitMigrationCopy(actor, run, migrationId);
    if (step.copy() == null && step.strictBasis() == null) return step.migration();

    var target = store.unitMigrationTarget(actor, run, migrationId);
    if (step.strictBasis() != null) {
      var client = worker(target.workerId());
      var proof = client.prepareUnits(wire(actor, run, target));
      return store.recordStrictUnitMigrationReady(actor, run, migrationId, step.strictBasis(), proof);
    }
    var proof = installConfirmed(run, target, step.copy());
    return store.recordUnitMigrationCopy(actor, run, migrationId, step.copy(), proof);
  }

  public UnitMigration switchUnit(Actor actor, Row run, String migrationId) {
    var migration = store.readUnitMigration(actor, run, migrationId);
    if (migration.state() != UnitMigration.State.FROZEN) {
      // 终态查询不依赖远端在线。未冻结时交由持久前置条件拒绝。
      return store.switchUnitMigration(actor, run, migrationId);
    }
    var target = store.unitMigrationTarget(actor, run, migrationId);
    if (!target.workerIdentity().equals(worker(target.workerId()).identity())) {
      throw new RunStartException("UNIT_MIGRATION_TARGET_SESSION_CHANGED", 409);
    }
    return store.switchUnitMigration(actor, run, migrationId);
  }

  /** 常规切换在一次协调调用内推进。切点与目标回执仍独立持久化，超时后继续使用原迁移身份。 */
  public UnitMigration cutoverUnit(Actor actor, Row run, String migrationId) {
    var migration = store.readUnitMigration(actor, run, migrationId);
    if (migration.state() == UnitMigration.State.SWITCHED || migration.state() == UnitMigration.State.CANCELLED) return migration;

    var target = store.unitMigrationTarget(actor, run, migrationId);
    if (!target.workerIdentity().equals(worker(target.workerId()).identity())) {
      throw new RunStartException("UNIT_MIGRATION_TARGET_SESSION_CHANGED", 409);
    }
    var frozen = store.freezeUnitMigration(actor, run, migrationId);
    if (frozen.state() != UnitMigration.State.FROZEN) return frozen;

    var copied = copyUnit(actor, run, migrationId);
    if (copied.state() != UnitMigration.State.FROZEN) return copied;
    return store.switchUnitMigration(actor, run, migrationId);
  }

  private WorkerPreparation.Command wire(Actor actor, Row run, StageReplica replica) {
    var references = store.references(actor, run);
    var command = UnitMigration.INITIAL_PLACEMENT.equals(replica.placementId())
        ? store.worker(actor, run).wire(run, references)
        : run.stageWorkerCommand(replica.commandId(), replica.workerIdentity(), new Identity(replica.stageId()), references);
    if (!replica.commandDigest().equals(command.digest())) {
      throw new RunStartException("STAGE_REPLICA_PREPARATION_PROOF_MISMATCH", 409);
    }
    return command;
  }

  private WorkerPreparationAuthority worker(String workerId) {
    var target = workers.get(workerId);
    if (target == null) throw new RunStartException("STAGE_WORKER_ADDRESS_UNKNOWN", 409);
    return target;
  }

  WorkerPreparationAuthority strictWorker(String workerId) {
    return worker(workerId);
  }
}
