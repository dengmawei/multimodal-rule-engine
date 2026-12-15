package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 固定关系为路由和全部必需成员提供同一份可复核的运行依据。 */
public final class FixedStageRelation {
  private static final int MAX_MEMBERS = 256;

  private FixedStageRelation() {}

  public static PackageDigest contentDigest(PublicValue.ObjectValue description) {
    return PlanningFingerprint.of("fixed-relation-content-v1", description);
  }

  public static Map<Identity, Set<Identity>> members(ResourceSnapshot snapshot) {
    if (snapshot == null || snapshot.kind() != ResourceSnapshot.Kind.RELATION
        || !snapshot.permittedActions().equals(Set.of("read"))
        || !snapshot.contentDigest().equals(contentDigest(snapshot.description()))
        || !snapshot.description().values().keySet().equals(Set.of("groups"))
        || !(snapshot.description().values().get("groups") instanceof PublicValue.ObjectValue groups)
        || groups.values().isEmpty() || groups.values().size() > MAX_MEMBERS) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_INVALID");
    }

    var result = new HashMap<Identity, Set<Identity>>();
    var devices = new HashSet<Identity>();
    for (var entry : groups.values().entrySet()) {
      if (!(entry.getValue() instanceof PublicValue.ListValue list) || list.values().isEmpty()
          || list.values().size() > MAX_MEMBERS) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_INVALID");
      }
      var groupDevices = new HashSet<Identity>();
      for (var item : list.values()) {
        if (!(item instanceof PublicValue.TextValue text)) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_INVALID");
        }
        var device = new Identity(text.value());
        if (!devices.add(device) || devices.size() > MAX_MEMBERS) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_INVALID");
        }
        groupDevices.add(device);
      }
      result.put(new Identity(entry.getKey()), Set.copyOf(groupDevices));
    }
    return Map.copyOf(result);
  }
}
