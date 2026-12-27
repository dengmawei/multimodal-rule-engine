package io.gewu.platform.packages.validation.checks;

import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.packages.validation.ValidationFailure;
import io.gewu.platform.sdk.ManagedProfile;
import io.gewu.platform.sdk.ManagedProfile.*;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.SAMPLING_GROUP_V1;

/** 规划器能识别的完整组合。目标宿主的执行与恢复能力必须由计划准入另行证明。 */
public final class ManagedDeclarations {
  private ManagedDeclarations() {}

  private static final Map<String, Entry> PROFILES = profiles();

  private static Map<String, Entry> profiles() {
    var result = new HashMap<String, Entry>();
    for (var entry : Entry.values()) {
      for (var clock : Clocks.values()) {
        for (int mask = 0; mask < (1 << Storage.values().length); mask++) {
          var storage = EnumSet.noneOf(Storage.class);
          for (var kind : Storage.values())
            if ((mask & (1 << kind.ordinal())) != 0) storage.add(kind);
          result.put(new ManagedProfile(entry, clock, storage).capability(), entry);
        }
      }
    }
    return Map.copyOf(result);
  }

  public static Set<String> recognized() { return PROFILES.keySet(); }

  static void check(Manifest manifest) {
    var required = manifest.requiredCapabilities();
    var entry = required.contains(SAMPLING_GROUP_V1) ? Entry.SAMPLING_GROUP : Entry.EVENT;
    for (String token : manifest.providedCapabilities()) {
      if (!token.startsWith(ManagedProfile.PREFIX)) continue;
      if (PROFILES.get(token) != entry)
        throw ValidationFailure.at("MANAGED_DECLARATION_MISMATCH", "manifest.json",
            "/providedCapabilities", "受管回调组合未知或与采样入口不符");
      if (!required.contains("KEYED_STATE_V1"))
        throw ValidationFailure.at("MANAGED_KEY_REQUIRED", "manifest.json",
            "/requiredCapabilities", "受管回调必须声明按键状态");
    }
  }
}
