package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.StateDescriptor;
import java.util.*;
import java.util.function.Supplier;

/** 编译控制端实际持有的采样版本。编译结果不代表运行提交，也不允许代替 Worker 的独立预留与恢复证明。 */
public final class SamplingRuntimePlanner {
  public record FormatSpec(StateDescriptor.Kind kind, String codec, String version) {}
  public record Profile(SamplingAdmission.Capacity capacity, Set<FormatSpec> formats,
                        Set<String> resourceClasses, boolean atomicRecovery) {}
  record Candidate(SamplingLifecycle.Ready ready, Compiled compiled, Target target, Profile profile) {}

  private final SamplingLifecycle lifecycle;
  private final Supplier<Profile> profile;

  public SamplingRuntimePlanner(SamplingLifecycle lifecycle, Supplier<Profile> profile) {
    this.lifecycle = lifecycle;
    this.profile = profile;
  }

  Candidate prepare(String bearer, String space, String graph) {
    var approval = profile.get();
    if (approval == null) throw new RunStartException("SAMPLING_CAPACITY_REQUIRED", 409);
    var ready = lifecycle.ready(bearer, space, graph);
    if (approval.capacity().partitions() != ready.current().partitions())
      throw new RunStartException("PARTITION_PLAN_MISMATCH", 409);
    var formats = new HashSet<Format>();
    for (var format : approval.formats())
      formats.add(new Format(format.kind(), new Identity(format.codec()), new Revision(format.version())));
    var resources = new HashSet<Identity>();
    approval.resourceClasses().forEach(value -> resources.add(new Identity(value)));
    var inputs = ready.inputs();
    var plan = ready.command().plan();
    boolean event = EventPlan.uses(plan);
    var target = new Target(ready.worker().capabilities(), formats, resources, Map.of(),
        event ? Set.of(new Identity("window"), new Identity("equal")) : Set.of(), approval.atomicRecovery());
    var compiled = PowerPlan.uses(plan)
        ? PowerChannel.compile(plan, inputs.snapshot(), inputs.admission().receipts(), target, approval.capacity())
        : MeterPlan.uses(plan)
        ? new MeterAdmission(inputs.admission().receipts()).compile(plan,
            (AssetBindingSnapshot) inputs.binding(), MeterChannel.profile(target), approval.capacity())
        : AlarmPlan.uses(plan)
        ? new AlarmAdmission(inputs.admission().receipts()).compile(plan,
            (AssetBindingSnapshot) inputs.binding(), AlarmChannel.strict(target), approval.capacity())
        : event
        ? new EventAdmission(inputs.admission().receipts()).compile(plan,
            (AssetBindingSnapshot) inputs.binding(), target, approval.capacity())
        : inputs.admission().compile(plan, inputs.snapshot(), target, approval.capacity());
    if (!approval.equals(profile.get()) || ready.expiresAtMillis() <= System.currentTimeMillis())
      throw new RunStartException("SAMPLING_APPROVAL_EXPIRED", 403);
    return new Candidate(ready, compiled, target, approval);
  }

  boolean approved(Candidate candidate) {
    return candidate.profile().equals(profile.get()) && candidate.ready().expiresAtMillis() > System.currentTimeMillis();
  }

  boolean current(Candidate candidate) {
    return approved(candidate) && lifecycle.current(candidate.ready());
  }

  Candidate forOperation(String bearer, String space, String operation) {
    var graph = lifecycle.graph(bearer, space, operation);
    var candidate = prepare(bearer, space, graph);
    if (!operation.equals(candidate.ready().command().runScope()))
      throw new RunStartException("RUN_SCOPE_MISMATCH", 409);
    return candidate;
  }

  public record Stage(String stageId, int partitions, int keys) {}
  public record View(String graphId, String graphRevision, String operationId, String version,
                     String planFingerprint, String compiledFingerprint, String partitionDigest, List<Stage> stages,
                     String rule) {}

  /** 面向操作者仅投影精确版本和分区规模，不返回取材凭据、写者许可及包回执原文。 */
  public View inspect(String bearer, String space, String graph) {
    var candidate = prepare(bearer, space, graph);
    var state = candidate.ready().current().state();
    var compiled = candidate.compiled();
    var partitioning = compiled.partitions();
    var stages = partitioning.selected().layouts().stream()
        .map(row -> new Stage(row.stageId().value(), row.usage().size(), row.assignments().size())).toList();
    return new View(graph, state.run().revision(), state.operation(), state.run().version(),
        state.run().fingerprint(), compiled.fingerprint().value(), partitioning.digest().value(), stages,
        compiled.graph().rules().value());
  }
}
