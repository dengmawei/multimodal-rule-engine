package io.gewu.examples.grid;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 路由、网格设备责任和机组汇合共用同一批冻结成员。 */
record GridMembership(ResourceSnapshot snapshot, Map<String, String> groupsByDevice, Map<String, List<String>> devicesByGroup) {
  static GridMembership read(ConfigView config, Map<Identity, ResourceSnapshot> resources) {
    var id = new Identity(GridDefinition.text(config, "relationId"));
    var snapshot = resources.get(id);
    if (snapshot == null || !id.equals(snapshot.resourceId()) || snapshot.kind() != ResourceSnapshot.Kind.RELATION
        || !snapshot.permittedActions().contains("read")
        || !(snapshot.description().values().get("groups") instanceof ObjectValue groups)
        || groups.values().isEmpty() || groups.values().size() > 128) {
      throw new IllegalArgumentException("GRID_RELATION_SNAPSHOT_REQUIRED");
    }

    var devices = new HashMap<String, String>();
    var roster = new HashMap<String, List<String>>();
    for (var entry : groups.values().entrySet()) {
      String group = new Identity(entry.getKey()).value();
      if (!(entry.getValue() instanceof ListValue members) || members.values().size() != 2) {
        throw new IllegalArgumentException("GRID_RELATION_REQUIRES_TWO_DISTINCT_MEMBERS");
      }
      var sorted = new TreeSet<String>();
      for (var member : members.values()) {
        if (!(member instanceof TextValue name)) throw new IllegalArgumentException("GRID_MEMBER_ID_INVALID");
        String device = new Identity(name.value()).value();
        if (devices.putIfAbsent(device, group) != null) throw new IllegalArgumentException("GRID_MEMBER_NOT_UNIQUE");
        sorted.add(device);
      }
      roster.put(group, List.copyOf(sorted));
    }
    return new GridMembership(snapshot, Map.copyOf(devices), Map.copyOf(roster));
  }

  Map<Identity, PackageDigest> dependencies() {
    return Map.of(snapshot.resourceId(), snapshot.contentDigest());
  }

  String group(String device) {
    var group = groupsByDevice.get(device);
    if (group == null) throw new IllegalArgumentException("GRID_DEVICE_NOT_IN_FIXED_RELATION");
    return group;
  }
}
