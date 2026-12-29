package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;

/**
 * 正式采样发布的两阶段取证。仅在服务间授权通道传递，接收端重验原文与整图绑定。
 * 分区成员取自本次核权的冻结资产。能力、状态格式与预算由受信宿主提供，编辑器不能指定。
 */
public record SamplingAdmission(Map<String, Receipt> receipts) {
  public record Receipt(String discovery, String discovered, String resolution, String resolved) {
    public Proof proof() {
      return Proof.capture(discovery, discovered, resolution, resolved);
    }
  }

  public record Capacity(int partitions, int computeConcurrency, int commitConcurrency,
                         long partitionBytes, long partitionTimers, long memberBytes, long memberTimers) {
    public Capacity {
      if (partitions <= 0 || partitions > 256 || partitionBytes <= 0 || memberBytes <= 0
          || partitionTimers < 0 || memberTimers < 0 || computeConcurrency <= 0 || commitConcurrency <= 0)
        throw new IllegalArgumentException("INVALID_PARTITION_BUDGET");
    }
  }

  public SamplingAdmission {
    receipts = Map.copyOf(receipts);
    if (receipts.isEmpty() || receipts.size() > 32) throw new IllegalArgumentException("PACKAGE_PROOF_REQUIRED");
  }

  public Compiled compile(ExecutionPlan plan, MultiRoleSnapshot snapshot, Target target, Capacity capacity) {
    var proofs = new HashMap<Identity, Proof>();
    var capabilities = new HashMap<Identity, Set<String>>();
    var stages = new ArrayList<PartitionPlanner.Stage>();
    var source = false;
    for (var spec : plan.nodes()) {
      var id = spec.resolved().nodeId();
      var receipt = receipts.get(id.value());
      if (receipt == null || proofs.put(id, receipt.proof()) != null)
        throw new IllegalArgumentException("PACKAGE_PROOF_REQUIRED");
      capabilities.put(id, spec.resolved().requiredCapabilities());
      if (spec.role() == ExecutionPlan.Role.SOURCE) {
        var resource = spec.resourceSnapshots().get(snapshot.ref().groupId());
        if (resource == null || !snapshot.ref().contentDigest().equals(resource.contentDigest())
            || !resource.description().values().keySet().equals(snapshot.content().members().keySet().stream()
                .map(Identity::value).collect(java.util.stream.Collectors.toSet())))
          throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");
        source = true;
      }
    }
    if (!source || proofs.size() != receipts.size()) throw new IllegalArgumentException("PACKAGE_BINDING_MISMATCH");

    var available = target.capabilities().stream().map(Identity::new).toList();
    var budget = new PartitionPlanner.Budget(capacity.partitionBytes(), capacity.partitionTimers(), available);
    for (var stage : plan.stages()) {
      var req = stage.demands();
      var keys = switch (req.partition().keyDomain().value()) {
        case "group" -> Set.of(snapshot.ref().groupId());
        case "asset" -> snapshot.content().members().keySet();
        default -> throw new IllegalArgumentException("SAMPLING_PARTITION_DOMAIN_UNSUPPORTED");
      };
      var members = keys.stream().sorted(Comparator.comparing(Identity::value)).map(key ->
          new PartitionPlanner.Member(key, capacity.memberBytes(), capacity.memberTimers(), null)).toList();
      var required = stage.nodeIds().stream().flatMap(id -> capabilities.get(id).stream())
          .distinct().map(Identity::new).toList();
      stages.add(new PartitionPlanner.Stage(stage.stageId(), req.partition(), req.orderingProfile(), required,
          Collections.nCopies(capacity.partitions(), budget), null, members));
    }
    var request = PartitionPlanner.Request.forSampling(plan, null, capacity.computeConcurrency(),
        capacity.commitConcurrency(), stages);
    var assets = new Assets(new AssetResourceRef.ReadScope(snapshot.ref().spaceId(), Set.of()), Map.of(),
        Map.of(snapshot.ref().contentDigest(), snapshot));
    return OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }
}
