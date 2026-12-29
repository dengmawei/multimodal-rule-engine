package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.json.WorkbenchMessages;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;

/** STRICT 机组链固定五个单分区。能力由宿主给出，可信进度必须在输入链上逐设备提供。 */
public record AlarmAdmission(Map<String, SamplingAdmission.Receipt> receipts) {
  public AlarmAdmission { receipts = Map.copyOf(receipts); }

  public Compiled compile(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                          SamplingAdmission.Capacity capacity) {
    AlarmPlan.verify(plan);
    var input = prepare(plan, snapshot, target, capacity);
    return OperatorPlanAdmission.compile(plan, input.proofs(), target, input.assets(), input.request(),
        PartitionPlanner.Strategy.STABLE);
  }

  /** 旁路保留在原计划中。隔离回放只能读取本次校验结果，不产生正式准入或交付授权。 */
  public static final class IsolatedAlarm implements PlanView {
    private final Identity space;
    private final ExecutionPlan graph;
    private final LogicalPartitionPlan partitions;
    private final PackageDigest fingerprint;
    private final List<Detail> details;

    private IsolatedAlarm(Identity space, ExecutionPlan graph, Validation verified) {
      this.space = space;
      this.graph = graph;
      partitions = verified.partitions();
      fingerprint = PlanningFingerprint.of("isolated-alarm-admission-v1", verified.basis());
      details = verified.details();
    }

    public Identity space() { return space; }
    public ExecutionPlan graph() { return graph; }
    public LogicalPartitionPlan partitions() { return partitions; }
    public PackageDigest fingerprint() { return fingerprint; }
    public WorkbenchMessages.Plan preview(WorkbenchMessages.GraphRef ref, String previewId, long editSequence,
                                          Identity node, String snapshotId) {
      return OperatorPlanAdmission.explain(this, details, ref, previewId, editSequence, node, snapshotId);
    }
  }

  public IsolatedAlarm compileIsolated(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                                       SamplingAdmission.Capacity capacity) {
    AlarmPlan.verifyStored(plan);
    if (plan.alarmDelivery() == null) throw new IllegalArgumentException("ALARM_DELIVERY_REQUIRED");
    var input = prepare(plan, snapshot, target, capacity);
    var verified = OperatorPlanAdmission.validate(plan, input.proofs(), target, input.assets(), input.request(),
        PartitionPlanner.Strategy.STABLE);
    return new IsolatedAlarm(input.assets().access().spaceId(), plan, verified);
  }

  private record Inputs(Map<Identity, Proof> proofs, Assets assets, PartitionPlanner.Request request) {}

  private Inputs prepare(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                         SamplingAdmission.Capacity capacity) {
    GroupTemperatureSnapshot.requireSource(snapshot);
    var ref = snapshot.ref();
    if (!plan.nodes().get(0).connector().descriptorDigest().equals(ref.contentDigest())
        || !plan.nodes().get(0).resolved().outputContracts().equals(Map.of("out", GroupTemperatureSnapshot.contract()))
        || !receipts.keySet().equals(Set.copyOf(AlarmPlan.IDS)) || capacity.partitions() != 1)
      throw new IllegalArgumentException("ALARM_SOURCE_MISMATCH");

    var proofs = new HashMap<Identity, Proof>();
    var stages = new ArrayList<PartitionPlanner.Stage>();
    var budget = new PartitionPlanner.Budget(capacity.partitionBytes(), capacity.partitionTimers(),
        target.capabilities().stream().sorted().map(Identity::new).toList());
    var member = new PartitionPlanner.Member(ref.groupId(), capacity.memberBytes(), capacity.memberTimers(), null);
    for (var spec : plan.nodes()) {
      var node = spec.resolved();
      var id = node.nodeId();
      if (target.progress().get(id) != RuntimeWindow.ProgressSource.VERIFIED_MARKER)
        throw new IllegalArgumentException("TRUSTED_PROGRESS_REQUIRED");
      proofs.put(id, receipts.get(id.value()).proof());
      stages.add(new PartitionPlanner.Stage(id, node.requirements().partition(),
          node.requirements().orderingProfile(), node.requiredCapabilities().stream().sorted().map(Identity::new).toList(),
          List.of(budget), null, List.of(member)));
    }
    var exchanges = plan.exchanges().stream().map(edge -> new PartitionPlanner.Exchange(
        edge.exchangeId(), edge.fromStage(), edge.toStage(), null, List.of())).toList();
    var request = new PartitionPlanner.Request(plan.planFingerprint(), PartitionPlanner.Preference.BALANCED,
        capacity.computeConcurrency(), capacity.commitConcurrency(), stages, exchanges);
    var assets = new Assets(new AssetResourceRef.ReadScope(ref.spaceId(), Set.of()), Map.of(),
        Map.of(ref.contentDigest(), snapshot));
    return new Inputs(proofs, assets, request);
  }
}
