package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.*;

public final class RunStart {
  private RunStart() {}

  /** 平台为隔离调试生成的不可从公开入口指定的任务和请求身份。 */
  public static boolean isDebugIdentity(String value) {
    return value != null && value.matches("dbg-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
  }

  public enum Phase { ACCEPTED, PREPARING, PREPARED, ABORTING, ABORTED, STOPPING, STOPPED, COMPLETED, FINISHED_HELD }
  public enum ReferenceState { PENDING, ACQUIRED, CLOSED }
  public record Actor(String tenantId, String orgId, String spaceId, String actorId, String serviceActor,
      long validUntilMillis) {
    public Actor {
      for (String id : List.of(tenantId, orgId, spaceId, actorId, serviceActor)) new Identity(id);
      if (validUntilMillis <= 0) throw new IllegalArgumentException("START_IDENTITY_EXPIRY_REQUIRED");
    }
  }

  public record Command(String requestId, String taskId, String graphId, String graphRevision, String planFingerprint) {
    public Command {
      new Identity(requestId);
      new Identity(taskId);
      new Identity(graphId);
      Long.parseLong(new Revision(graphRevision).value());
      new PackageDigest(planFingerprint);
    }
  }

  public record Row(String operationId, String tenantId, String orgId, String spaceId, String actorId, String serviceActor,
      String requestId, String taskId, String graphId, String graphRevision, String planFingerprint, String runId,
      String runScope, Phase phase, String runSpecFingerprint, String planPayloadDigest, String planPayload, String reason) {
    public Command command() { return new Command(requestId, taskId, graphId, graphRevision, planFingerprint); }

    public Spec spec() {
      if (runSpecFingerprint == null || planPayloadDigest == null || planPayload == null)
        throw new RunStartException("RUN_SPEC_NOT_FIXED", 409);
      var prepared = Spec.from(command(), ExecutionPlanCodec.fromStored(new PackageDigest(planPayloadDigest), planPayload));
      if (!runSpecFingerprint.equals(prepared.fingerprint())) throw new IllegalStateException("RUN_SPEC_INTEGRITY_CHECK_FAILED");
      return prepared;
    }

    public WorkerPreparation.Command workerCommand(String id, String worker, String session, List<Reference> references) {
      return workerCommand(id,worker,session,references,null);
    }

    public WorkerPreparation.Command workerCommand(String id,String worker,String session,List<Reference> references,
        WorkerPreparation.RecoveryPoint recoveryPoint) {
      var fixed = spec();
      var bindings = references.stream().map(ref -> new WorkerPreparation.Binding(ref.referenceId(),ref.digest(),
          ref.catalogGeneration(),ref.validationAttemptId())).toList();
      return new WorkerPreparation.Command(id,worker,session,spaceId,runId,runScope,graphId,graphRevision,fixed.fingerprint(),
          fixed.frozen().digest().value(),fixed.frozen().payload(),bindings,recoveryPoint);
    }

    /** 新阶段副本使用原运行的冻结图和已取得的包保护，目标会话或请求身份变化会改变准备摘要。 */
    public WorkerPreparation.Command stageWorkerCommand(String id, WorkerPreparation.IdentityProof target,
        Identity stageId, List<Reference> references) {
      var fixed = spec();
      var plan = ExecutionPlanCodec.read(fixed.frozen());
      var stage = plan.stages().stream().filter(candidate -> stageId.equals(candidate.stageId())
          && candidate.role() == ExecutionPlan.Role.OPERATOR).findFirst()
          .orElseThrow(() -> new RunStartException("STAGE_REPLICA_PLAN_MISMATCH", 409));
      var nodes = Set.copyOf(stage.nodeIds());
      var protectedPackages = new TreeMap<String, WorkerPreparation.Binding>();
      for (var node : plan.nodes()) {
        var resolved = node.resolved();
        if (!nodes.contains(resolved.nodeId())) continue;
        var digest = resolved.packageDigest().value();
        var protection = references.stream().filter(ref -> operationId.equals(ref.operationId())
            && ref.state() == ReferenceState.ACQUIRED && digest.equals(ref.digest())
            && resolved.operatorType().equals(ref.operatorType())
            && node.catalogGeneration().value().equals(ref.catalogGeneration())
            && node.validationAttempt().value().equals(ref.validationAttemptId())).findFirst()
            .orElseThrow(() -> new RunStartException("STAGE_PACKAGE_PROTECTION_REQUIRED", 409));
        protectedPackages.put(digest, new WorkerPreparation.Binding(protection.referenceId(), protection.digest(),
            protection.catalogGeneration(), protection.validationAttemptId()));
      }
      return new WorkerPreparation.Command(id, target.workerId(), target.sessionId(), spaceId, runId, runScope, graphId,
          graphRevision, fixed.fingerprint(), fixed.frozen().digest().value(), fixed.frozen().payload(),
          List.copyOf(protectedPackages.values()), null, stageId.value());
    }
  }

  public record WorkerCommand(String operationId, String commandId, String workerId, String sessionId, String sdkDigest,
      String commandDigest, String state,Integer recoveryPosition,String recoveryPrefix) {
    public WorkerPreparation.Command wire(Row row, List<Reference> references) {
      if (!operationId.equals(row.operationId())) throw new IllegalStateException("WORKER_COMMAND_OWNER_CHANGED");
      var point=recoveryPosition==null ? null : new WorkerPreparation.RecoveryPoint(recoveryPosition,recoveryPrefix);
      var wire = row.workerCommand(commandId,workerId,sessionId,references,point);
      if (!commandDigest.equals(wire.digest())) throw new IllegalStateException("WORKER_COMMAND_DIGEST_CHANGED");
      return wire;
    }
  }

  public record Binding(String digest, String operatorType, String catalogGeneration, String validationAttemptId) {}

  public record Reference(String operationId, String referenceId, String requestId, String digest, String operatorType,
      String catalogGeneration, String validationAttemptId, ReferenceState state) {}

  public record Spec(String fingerprint, ExecutionPlanCodec.Frozen frozen, List<Binding> bindings) {
    public Spec {
      bindings = List.copyOf(bindings);
    }

    public static Spec from(Command command, ExecutionPlanCodec.Frozen frozen) {
      ExecutionPlan plan = ExecutionPlanCodec.read(frozen);
      if (!command.planFingerprint().equals(plan.planFingerprint().value()))
        throw new RunStartException("START_PLAN_CHANGED", 409);
      var bindings = new TreeMap<String, Binding>();
      for (var node : plan.nodes()) {
        var binding = new Binding(node.resolved().packageDigest().value(), node.resolved().operatorType(),
            node.catalogGeneration().value(), node.validationAttempt().value());
        var prior = bindings.putIfAbsent(binding.digest(), binding);
        if (prior != null && !prior.equals(binding)) throw new RunStartException("START_PACKAGE_BINDING_CONFLICT", 409);
      }
      // 运行身份与放置不参与摘要。按原 RunSpec 续跑时可复核相同业务内容。
      String fingerprint = WorkerPreparation.fingerprint(command.graphId(),command.graphRevision(),frozen.digest().value());
      return new Spec(fingerprint, frozen, List.copyOf(bindings.values()));
    }
  }
}
