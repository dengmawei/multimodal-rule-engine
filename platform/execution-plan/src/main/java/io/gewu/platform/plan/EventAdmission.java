package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;

/** 正式窗口按来源成员建键，在同窗汇总边换为机组。成员与换键关系只能来自同一获准原件。 */
public record EventAdmission(Map<String, SamplingAdmission.Receipt> receipts) {
  public EventAdmission {
    receipts = Map.copyOf(receipts);
  }

  public Compiled compile(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                          SamplingAdmission.Capacity capacity) {
    var types = List.of("gewu.industrial.window-reading", "gewu.industrial.window-statistics",
        "gewu.industrial.same-window");
    var ids = List.of("source", "window", "equal");
    if (plan.nodes().size() != 3 || plan.stages().size() != 3 || plan.exchanges().size() != 2
        || plan.terminals().size() != 1 || capacity.partitions() != 1
        || !receipts.keySet().equals(Set.copyOf(ids)) || !target.progress().isEmpty())
      throw new IllegalArgumentException("WINDOW_CHAIN_REQUIRED");

    var proofs = new HashMap<Identity, Proof>();
    var stages = new ArrayList<PartitionPlanner.Stage>();
    var exchanges = new ArrayList<PartitionPlanner.Exchange>();
    var budget = new PartitionPlanner.Budget(capacity.partitionBytes(), capacity.partitionTimers(),
        target.capabilities().stream().sorted().map(Identity::new).toList());
    var ref = snapshot.ref();
    for (int i = 0; i < ids.size(); i++) {
      var id = new Identity(ids.get(i));
      var spec = plan.nodes().stream().filter(n -> id.equals(n.resolved().nodeId())).findFirst().orElseThrow();
      var node = spec.resolved();
      var stage = plan.stages().get(i);
      if (!types.get(i).equals(node.operatorType()) || !stage.nodeIds().equals(List.of(id))
          || spec.role() != (i == 0 ? Role.SOURCE : Role.OPERATOR) || stage.role() != spec.role()
          || (i == 0) != (spec.connector() != null))
        throw new IllegalArgumentException("WINDOW_CHAIN_REQUIRED");
      if (i > 0 && (!new TextValue("TIMELY").equals(node.canonicalConfig().value().values().get("policy"))
          || !target.reliableCutoff().contains(id)))
        throw new IllegalArgumentException("RELIABLE_CUTOFF_REQUIRED");

      proofs.put(id, receipts.get(id.value()).proof());
      var keys = i == 2 ? List.of(ref.groupId()) : snapshot.members();
      var members = keys.stream().map(key -> new PartitionPlanner.Member(key, capacity.memberBytes(),
          capacity.memberTimers(), null)).toList();
      var required = node.requiredCapabilities().stream().sorted().map(Identity::new).toList();
      stages.add(new PartitionPlanner.Stage(stage.stageId(), stage.demands().partition(),
          stage.demands().orderingProfile(), required, List.of(budget), null, members));
      if (i == 0) continue;

      var previous = plan.stages().get(i - 1);
      var edge = plan.exchanges().stream().filter(e -> e.toStage().equals(stage.stageId()))
          .findFirst().orElseThrow();
      if (!edge.fromStage().equals(previous.stageId())
          || !edge.edge().from().equals(new PortRef(previous.nodeIds().get(0), new Identity("out")))
          || !edge.edge().to().equals(new PortRef(id, new Identity("in")))
          || edge.mode() != (i == 2 ? Mode.KEY_BY : Mode.FORWARD))
        throw new IllegalArgumentException("WINDOW_EXCHANGE_MISMATCH");

      if (i == 2) {
        var expected = new TreeMap<String, PublicValue>();
        snapshot.members().forEach(key -> expected.put(key.value(), new Int32Value(1)));
        var description = new ObjectValue(Map.of("group", new TextValue(ref.groupId().value()),
            "members", new ObjectValue(expected)));
        if (spec.resourceSnapshots().size() != 1 || !spec.resourceSnapshots().values().iterator().next()
            .description().equals(description)) throw new IllegalArgumentException("WINDOW_RELATION_MISMATCH");
        exchanges.add(PartitionPlanner.Exchange.toGroup(edge.exchangeId(), edge.fromStage(), stage.stageId(), snapshot));
      } else {
        exchanges.add(new PartitionPlanner.Exchange(edge.exchangeId(), edge.fromStage(), stage.stageId(), null, List.of()));
      }
    }

    var request = new PartitionPlanner.Request(plan.planFingerprint(), PartitionPlanner.Preference.BALANCED,
        capacity.computeConcurrency(), capacity.commitConcurrency(), stages, exchanges);
    var assets = new Assets(new AssetResourceRef.ReadScope(ref.spaceId(), Set.of()), Map.of(),
        Map.of(ref.contentDigest(), snapshot));
    return OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }
}
