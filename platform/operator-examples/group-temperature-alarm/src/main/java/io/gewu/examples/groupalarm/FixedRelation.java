package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 只读取随计划冻结的成员快照。目录热更新不改变已有运行的机组成员和时间依赖。 */
record FixedRelation(ResourceSnapshot snapshot, Map<String, String> groupByDevice, Map<String, Set<String>> members) {
  private static final int MAX_MEMBERS_PER_GROUP = 32;
  private static final int MAX_GROUPS = 128;

  static FixedRelation bound(ConfigView config, Map<Identity, ResourceSnapshot> resources) {
    var id = TemperatureConfig.relationId(config);
    var snapshot = resources.get(id);
    if (snapshot == null || snapshot.kind() != ResourceSnapshot.Kind.RELATION
        || !snapshot.permittedActions().contains("read")
        || !(snapshot.description().values().get("groups") instanceof ObjectValue groups)
        || groups.values().isEmpty() || groups.values().size() > MAX_GROUPS) {
      throw new IllegalArgumentException("TEMPERATURE_FIXED_RELATION_REQUIRED");
    }

    var groupByDevice = new HashMap<String, String>();
    var members = new HashMap<String, Set<String>>();
    for (var group : groups.values().entrySet()) {
      String groupId = new Identity(group.getKey()).value();
      if (!(group.getValue() instanceof ListValue devices)
          || devices.values().isEmpty() || devices.values().size() > MAX_MEMBERS_PER_GROUP) {
        throw new IllegalArgumentException("TEMPERATURE_RELATION_MEMBERS_INVALID");
      }
      var ordered = new TreeSet<String>();
      for (var device : devices.values()) {
        if (!(device instanceof TextValue text)) throw new IllegalArgumentException("TEMPERATURE_RELATION_DEVICE_INVALID");
        String deviceId = new Identity(text.value()).value();
        if (groupByDevice.putIfAbsent(deviceId, groupId) != null) {
          throw new IllegalArgumentException("TEMPERATURE_RELATION_DUPLICATE_DEVICE");
        }
        ordered.add(deviceId);
      }
      members.put(groupId, Set.copyOf(ordered));
    }
    return new FixedRelation(snapshot, Map.copyOf(groupByDevice), Map.copyOf(members));
  }

  Map<Identity, PackageDigest> dependencies() {
    return Map.of(snapshot.resourceId(), snapshot.contentDigest());
  }
}
