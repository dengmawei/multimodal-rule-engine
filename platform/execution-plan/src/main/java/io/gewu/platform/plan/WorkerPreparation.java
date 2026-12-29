package io.gewu.platform.plan;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 控制面到工作节点的准备命令。准备身份和执行授权的生命周期独立。 */
public final class WorkerPreparation {
  private WorkerPreparation() {}

  public record IdentityProof(String workerId, String sessionId, String sdkDigest) {
    public IdentityProof {
      new Identity(workerId);
      new Identity(sessionId);
      new PackageDigest(sdkDigest);
    }
  }

  public record Binding(String referenceId, String packageDigest, String catalogGeneration, String validationAttemptId) {
    public Binding {
      new Identity(referenceId);
      new PackageDigest(packageDigest);
      Long.parseLong(new Revision(catalogGeneration).value());
      new Identity(validationAttemptId);
    }
  }

  /** 替代实例从控制面已验证的父前缀之后接收第一个轮次。 */
  public record RecoveryPoint(int sourcePosition,String prefixDigest) {
    public RecoveryPoint {
      if (sourcePosition<0 || sourcePosition>256) throw new IllegalArgumentException("WORKER_RECOVERY_POSITION_INVALID");
      new PackageDigest(prefixDigest);
    }
  }

  public record Command(String commandId, String workerId, String sessionId, String spaceId, String runId, String runScope,
      String graphId, String graphRevision, String runSpecFingerprint, String planPayloadDigest, String planPayload,
      List<Binding> bindings, RecoveryPoint recoveryPoint,
      @JsonInclude(JsonInclude.Include.NON_NULL) String selectedStageId) {
    public Command(String commandId,String workerId,String sessionId,String spaceId,String runId,String runScope,
        String graphId,String graphRevision,String runSpecFingerprint,String planPayloadDigest,String planPayload,List<Binding> bindings) {
      this(commandId,workerId,sessionId,spaceId,runId,runScope,graphId,graphRevision,runSpecFingerprint,planPayloadDigest,
          planPayload,bindings,null,null);
    }

    public Command(String commandId,String workerId,String sessionId,String spaceId,String runId,String runScope,
        String graphId,String graphRevision,String runSpecFingerprint,String planPayloadDigest,String planPayload,
        List<Binding> bindings,RecoveryPoint recoveryPoint) {
      this(commandId,workerId,sessionId,spaceId,runId,runScope,graphId,graphRevision,runSpecFingerprint,planPayloadDigest,
          planPayload,bindings,recoveryPoint,null);
    }

    public Command {
      for (String id : List.of(commandId,workerId,sessionId,spaceId,runId,runScope,graphId)) new Identity(id);
      if (selectedStageId != null) {
        new Identity(selectedStageId);
        if (recoveryPoint != null) throw new IllegalArgumentException("WORKER_STAGE_PREPARATION_SAMPLE_PREFIX_UNSUPPORTED");
      }
      if (!fingerprint(graphId,graphRevision,planPayloadDigest).equals(runSpecFingerprint))
        throw new IllegalArgumentException("WORKER_RUN_SPEC_FINGERPRINT_MISMATCH");
      new ExecutionPlanCodec.Frozen(new PackageDigest(planPayloadDigest),planPayload);
      if (bindings.isEmpty() || bindings.size()>32) throw new IllegalArgumentException("WORKER_BINDING_LIMIT");
      var sorted = new TreeMap<String,Binding>();
      var references = new HashSet<String>();
      for (Binding binding : bindings) {
        if (sorted.putIfAbsent(binding.packageDigest(),binding)!=null || !references.add(binding.referenceId()))
          throw new IllegalArgumentException("WORKER_BINDING_DUPLICATE");
      }
      bindings = List.copyOf(sorted.values());
    }

    public String digest() {
      var fields = new ArrayList<>(List.of("worker-prepare-v1",commandId,workerId,sessionId,spaceId,runId,runScope,
          runSpecFingerprint,planPayloadDigest));
      for (Binding binding : bindings) fields.addAll(List.of(binding.referenceId(),binding.packageDigest(),
          binding.catalogGeneration(),binding.validationAttemptId()));
      if (recoveryPoint!=null) fields.addAll(List.of("confirmed-sample-prefix-v1",Integer.toString(recoveryPoint.sourcePosition()),
          recoveryPoint.prefixDigest()));
      if (selectedStageId != null) fields.addAll(List.of("selected-stage-v1", selectedStageId));
      return digestFields(fields);
    }

    public int firstSamplePosition() { return recoveryPoint==null ? 1 : recoveryPoint.sourcePosition()+1; }

    public ExecutionPlan plan() {
      var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(new PackageDigest(planPayloadDigest),planPayload));
      var expected = new HashMap<String,Binding>();
      bindings.forEach(binding -> expected.put(binding.packageDigest(),binding));
      var seen = new HashSet<String>();
      for (var node : nodesForPreparation(plan)) {
        String digest = node.resolved().packageDigest().value();
        var binding = expected.get(digest);
        if (binding == null || !binding.catalogGeneration().equals(node.catalogGeneration().value())
            || !binding.validationAttemptId().equals(node.validationAttempt().value()))
          throw new IllegalArgumentException("WORKER_PLAN_PACKAGE_BINDING_MISMATCH");
        seen.add(digest);
      }
      if (seen.size()!=bindings.size()) throw new IllegalArgumentException("WORKER_UNEXPECTED_PACKAGE_BINDING");
      return plan;
    }

    public Optional<ExecutionPlan.StageSpec> selectedStage(ExecutionPlan plan) {
      if (selectedStageId == null) return Optional.empty();
      var stage = plan.stages().stream().filter(candidate -> selectedStageId.equals(candidate.stageId().value())
          && candidate.role() == ExecutionPlan.Role.OPERATOR).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("WORKER_STAGE_PREPARATION_PLAN_MISMATCH"));
      return Optional.of(stage);
    }

    /** 阶段副本共享原冻结图和算子摘要，但只保管该阶段需要的包引用。 */
    public List<ExecutionPlan.NodeSpec> nodesForPreparation(ExecutionPlan plan) {
      // 包括缓存命中和按阶段预留，不能让旧宿主忽略告警交付责任。
      AlarmPlan.requireRuntime(plan);
      return selectedStage(plan).map(stage -> {
        var ids = Set.copyOf(stage.nodeIds());
        return plan.nodes().stream().filter(node -> ids.contains(node.resolved().nodeId())).toList();
      }).orElseGet(plan::nodes);
    }
  }

  public record Receipt(String commandId, String workerId, String sessionId, String runId, String commandDigest,
      String state) {
    public static final String OPERATORS_PREPARED = "OPERATORS_PREPARED";
    public static final String CLOSING = "CLOSING";
    public static final String CLOSED = "CLOSED";

    public Receipt {
      for (String id : List.of(commandId,workerId,sessionId,runId)) new Identity(id);
      new PackageDigest(commandDigest);
      if (!Set.of(OPERATORS_PREPARED,CLOSING,CLOSED).contains(state)) throw new IllegalArgumentException("WORKER_RECEIPT_STATE");
    }

    public void require(Command command) {
      if (!commandId.equals(command.commandId()) || !workerId.equals(command.workerId())
          || !sessionId.equals(command.sessionId()) || !runId.equals(command.runId()) || !commandDigest.equals(command.digest()))
        throw new IllegalArgumentException("WORKER_RECEIPT_MISMATCH");
    }
  }

  public static String fingerprint(String graphId, String graphRevision, String planPayloadDigest) {
    new Identity(graphId);
    Long.parseLong(new Revision(graphRevision).value());
    new PackageDigest(planPayloadDigest);
    return digestFields(List.of("sample-run-spec-v1",graphId,graphRevision,planPayloadDigest));
  }

  private static String digestFields(List<String> fields) {
    return PackageDigest.ofBytes(String.join("\n",fields).getBytes(StandardCharsets.UTF_8)).value();
  }
}
