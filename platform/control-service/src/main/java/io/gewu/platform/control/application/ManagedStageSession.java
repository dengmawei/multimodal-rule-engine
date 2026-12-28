package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunTransfer.Scope;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.util.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 固定运行的诊断持有者。仅允许冻结范围里的当前会话登记，控制库和原日志不同步时保留缺段。 */
public final class ManagedStageSession implements AutoCloseable {
  private final Scope scope;
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final StageObservations.Registration registration;
  private final Set<Identity> members;
  private final Set<Identity> sources;

  public ManagedStageSession(ManagedRunLifecycle runs, PartitionAuthority partitions, PointRunObservations observations,
                             PointRunObservations.Scope tenant, Scope scope, GraphRef graph, Identity version,
                             Set<Identity> members, Set<Identity> sources, Set<String> roles,
                             StageObservations.Archive archive, StageObservations.Sampler sampler) {
    this.scope = scope;
    this.runs = runs;
    this.partitions = partitions;
    this.members = Set.copyOf(members);
    this.sources = Set.copyOf(sources);
    require(scope.space().value().equals(tenant.space()) && !members.isEmpty() && !sources.isEmpty(),
        "OBSERVATION_SCOPE_REQUIRED");
    registration = observations.stages().track(tenant, graph, scope.run().value(), version.value(), roles, archive, sampler);
  }

  /** 备份读数来自预先登记的 Worker，未取得时须传空，禁止根据计算头补出 ClickHouse 进度。 */
  public void record(IdentityProof worker, Authority owner, StageProgress point) {
    runs.requireCurrent(scope, worker, owner);

    var context = point.window().context();
    var compute = point.compute();
    var key = owner.head().partition();
    require(members.contains(new Identity(context.objectId())) && sources.contains(new Identity(context.sourceId()))
        && key.stageId().value().equals(compute.stageId()) && key.partitionId().value().equals(compute.partitionId())
        && key.version().value().equals(compute.version()) && compute.committed() == owner.head().commitSeq()
        && compute.ownerEpoch().equals(Long.toString(owner.ownerEpoch())), "OBSERVATION_SCOPE_MISMATCH");
    if (point.backup() != null)
      require(worker.workerId().equals(point.backup().observation().query().workerId()), "BACKUP_WORKER_MISMATCH");

    var latest = partitions.latest(scope, worker, owner).orElse(null);
    if (latest == null) {
      require(owner.head().commitSeq() == 0 && compute.unresolved() == null, "COMPUTE_HEAD_MISMATCH");
    } else {
      var head = latest.outcome() == Outcome.COMMITTED ? latest.candidate() : latest.before();
      Long unresolved = latest.outcome() == Outcome.UNKNOWN ? latest.candidate().commitSeq() : null;
      require(owner.head().equals(head) && Objects.equals(unresolved, compute.unresolved()), "COMPUTE_HEAD_MISMATCH");
    }

    runs.requireCurrent(scope, worker, owner);
    registration.record(point);
  }

  void guard(java.util.function.BooleanSupplier current) { registration.guard(current); }

  @Override public void close() { registration.close(); }
}
