package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;
import io.gewu.platform.json.*;
import io.gewu.platform.contracts.PublicValue.*;

/** 逐业务测点校验口径、日历和可累加性。班、日两支各自持有相同原始差值的派生权。 */
public record MeterAdmission(Map<String, SamplingAdmission.Receipt> receipts) {
  public MeterAdmission { receipts = Map.copyOf(receipts); }

  public Compiled compile(ExecutionPlan plan, AssetBindingSnapshot snapshot, Target target,
                          SamplingAdmission.Capacity capacity) {
    MeterPlan.verify(plan);
    MeterSource.requireSource(snapshot);
    var ref = snapshot.ref();
    if (!plan.nodes().get(0).connector().descriptorDigest().equals(ref.contentDigest())
        || !receipts.keySet().equals(Set.copyOf(MeterPlan.IDS)) || capacity.partitions() != 1)
      throw new IllegalArgumentException("METER_SOURCE_MISMATCH");

    var proofs = new HashMap<Identity, Proof>();
    var stages = new ArrayList<PartitionPlanner.Stage>();
    var budget = new PartitionPlanner.Budget(capacity.partitionBytes(), capacity.partitionTimers(),
        target.capabilities().stream().sorted().map(Identity::new).toList());
    var points = snapshot.members().stream().map(id -> snapshot.bindings().get(id).businessPointId()).toList();
    var members = points.stream().map(id -> new PartitionPlanner.Member(
        id, capacity.memberBytes(), capacity.memberTimers(), null)).toList();
    for (var spec : plan.nodes()) {
      var node = spec.resolved();
      var id = node.nodeId();
      if (id.value().equals("delta") && target.progress().get(id) != RuntimeWindow.ProgressSource.VERIFIED_MARKER)
        throw new IllegalArgumentException("TRUSTED_PROGRESS_REQUIRED");
      proofs.put(id, receipts.get(id.value()).proof());
      stages.add(new PartitionPlanner.Stage(id, node.requirements().partition(),
          node.requirements().orderingProfile(), node.requiredCapabilities().stream().sorted().map(Identity::new).toList(),
          List.of(budget), null, members));
    }
    var exchanges = plan.exchanges().stream().map(edge -> new PartitionPlanner.Exchange(
        edge.exchangeId(), edge.fromStage(), edge.toStage(), null, List.of())).toList();
    var request = new PartitionPlanner.Request(plan.planFingerprint(), PartitionPlanner.Preference.BALANCED,
        capacity.computeConcurrency(), capacity.commitConcurrency(), stages, exchanges);
    var config = plan.nodes().get(2).resolved().canonicalConfig().value();
    var scope = new AssetResourceRef(ref.spaceId(), AssetResourceRef.Kind.METERING_SCOPE,
        new Identity(text(config, "scopeId")), new Revision(text(config, "scopeVersion")));
    var calendar = new AssetResourceRef(ref.spaceId(), AssetResourceRef.Kind.PRODUCTION_CALENDAR,
        new Identity(text(config, "calendarId")), new Revision(text(config, "calendarVersion")));
    var access = new AssetResourceRef.ReadScope(ref.spaceId(), Set.of(scope, calendar));
    var snapshots = plan.nodes().get(2).resourceSnapshots();
    var json = new ConfigurationJsonCodec();
    var codec = new MeteringResourceJsonCodec();
    var meters = codec.readScope(json.resourceJson(snapshots.get(scope.resourceId()).description()), scope, access);
    var days = calendar(plan);
    meters.requireAdditive(points, Set.copyOf(snapshot.members()), days.startMillis(), days.expiresAtMillis());
    var assets = new Assets(access, Map.of(scope, codec.writeScope(meters), calendar, codec.writeCalendar(days)),
        Map.of(ref.contentDigest(), snapshot));
    return OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }

  public static ProductionCalendar calendar(ExecutionPlan plan) {
    MeterPlan.verify(plan);
    var node = plan.nodes().get(2);
    var config = node.resolved().canonicalConfig().value();
    var space = new Identity(text(config, "spaceId"));
    var ref = new AssetResourceRef(space, AssetResourceRef.Kind.PRODUCTION_CALENDAR,
        new Identity(text(config, "calendarId")), new Revision(text(config, "calendarVersion")));
    var original = (ObjectValue) node.resourceSnapshots().get(ref.resourceId()).description().values().get("published");
    return new MeteringResourceJsonCodec().readCalendar(new ConfigurationJsonCodec().resourceJson(original),
        ref, new AssetResourceRef.ReadScope(space, Set.of(ref)));
  }

  private static String text(ObjectValue config, String key) {
    if (config.values().get(key) instanceof TextValue value) return value.value();
    throw new IllegalArgumentException("METER_SCOPE_MISMATCH");
  }
}
