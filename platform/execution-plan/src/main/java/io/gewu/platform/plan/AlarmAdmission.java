package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;

/** STRICT 机组链固定五个单分区。能力由宿主给出，可信进度必须在输入链上逐设备提供。 */
public record AlarmAdmission(Map<String, SamplingAdmission.Receipt> receipts) {
  public AlarmAdmission { receipts = Map.copyOf(receipts); }

  public Compiled compile(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                          SamplingAdmission.Capacity capacity) {
    AlarmPlan.verify(plan);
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
    return OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }
}
