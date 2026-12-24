package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.require;

import io.gewu.platform.asset.PointProduction.Write;
import java.util.*;

/** 空间内业务点 ID 唯一，点码只在所属实例内唯一。拟建点尚无实体行，两种身份都由预留保护。 */
final class PointReservations {
  private final Set<String> ids = new HashSet<>();
  private final Map<String, Set<String>> codes = new HashMap<>();

  void retain(Write write) {
    if (write.create()) {
      ids.add(write.point().businessPointId());
      codes.computeIfAbsent(write.point().assetId(), ignored -> new HashSet<>()).add(write.pointCode());
    }
  }

  boolean conflicts(String asset, String business, String code) {
    return ids.contains(business) || codes.getOrDefault(asset, Set.of()).contains(code);
  }

  void check(String asset, String business, String code) {
    require(!conflicts(asset, business, code), "/points", "POINT_PRODUCER_CONFLICT");
  }

  void checkUpgrade(String asset, boolean allowExtensions) {
    require(allowExtensions || !codes.containsKey(asset), "/templateRevision", "POINT_PRODUCER_CONFLICT");
  }
}
