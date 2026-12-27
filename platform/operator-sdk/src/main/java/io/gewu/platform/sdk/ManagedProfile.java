package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.Domain;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.SAMPLING_GROUP_V1;

/**
 * 组合声明随原能力集合传递。一个令牌承诺所选输入和到期均可读写同一份状态，
 * 并在同一位置恢复状态、动作代次、进度和输入。单项能力不能相加替代整组证明。
 */
public record ManagedProfile(Entry entry, Clocks clocks, Set<Storage> storage) {
  public enum Entry { EVENT, SAMPLING_GROUP }
  public enum Clocks { EVENT_TIME, RUNTIME_CLOCK, DUAL }
  public enum Storage { VALUE, WINDOW, MAP }

  public static final String PREFIX = "MANAGED_CALLBACKS_";
  public static final int MAX_WINDOWS = 16;
  public static final int MAX_TIMERS = 64;
  public static final int MAX_BYTES = 16_384;

  public ManagedProfile {
    Objects.requireNonNull(entry);
    Objects.requireNonNull(clocks);
    storage = Set.copyOf(storage);
  }

  /** 清单 providedCapabilities、节点 requiredCapabilities 与目标已验证集合使用相同文本。 */
  public String capability() {
    String token = PREFIX + "V2." + entry + "." + clocks;
    for (var kind : Storage.values()) if (storage.contains(kind)) token += "." + kind;
    return token;
  }

  public boolean supports(Domain domain) {
    Objects.requireNonNull(domain);
    return clocks == Clocks.DUAL || clocks.name().equals(domain.name());
  }

  public static boolean requested(ResolvedNode node) {
    return node.requiredCapabilities().stream().anyMatch(cap -> cap.startsWith(PREFIX));
  }

  /** 只接受首期可恢复的内建格式。窗口按每个状态最多同时打开 16 个预留总额。 */
  public static ManagedProfile require(ResolvedNode node, Set<String> available) {
    var caps = node.requiredCapabilities();
    var requirements = node.requirements();
    if (requirements.partition().keyDomain() == null
        || requirements.asyncMode() != NodeRequirements.AsyncMode.NONE
        || node.asyncOperation() != null || !node.codecs().isEmpty()
        || !caps.contains("KEYED_STATE_V1")
        || caps.stream().anyMatch(cap -> !cap.startsWith(PREFIX)
            && !Set.of("KEYED_STATE_V1", SAMPLING_GROUP_V1, "PORT_DISCOVERY_V1").contains(cap)))
      throw new IllegalArgumentException("MANAGED_COMBINATION_UNSUPPORTED");

    var kinds = EnumSet.noneOf(Storage.class);
    long remaining = MAX_BYTES;
    if (node.stateDescriptors().size() > 16) throw new IllegalArgumentException("MANAGED_STATE_LIMIT");
    for (var state : node.stateDescriptors()) {
      boolean map = state.kind() == StateDescriptor.Kind.MAP;
      boolean window = state.namespaceSchema() != null;
      if (state.kind() == StateDescriptor.Kind.LIST
          || map && (window || state.mapKeySchema() != ValueType.Primitive.STRING)
          || window && !ManagedTime.WINDOW_NAMESPACE.equals(state.namespaceSchema())
          || state.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE
          || !state.codecId().value().equals("public-value-json")
          || !state.stateFormatVersion().value().equals("1"))
        throw new IllegalArgumentException("MANAGED_STATE_UNSUPPORTED");

      int copies = window ? MAX_WINDOWS : 1;
      var limit = state.resourceLimit();
      if (limit.maximumBytes() > remaining / copies || limit.maximumEntries() > (map ? 256 : 1))
        throw new IllegalArgumentException("MANAGED_STATE_LIMIT");
      remaining -= limit.maximumBytes() * copies;
      kinds.add(map ? Storage.MAP : window ? Storage.WINDOW : Storage.VALUE);
    }

    var entry = caps.contains(SAMPLING_GROUP_V1) ? Entry.SAMPLING_GROUP : Entry.EVENT;
    var tokens = caps.stream().filter(cap -> cap.startsWith(PREFIX)).toList();
    for (var clocks : Clocks.values()) {
      var profile = new ManagedProfile(entry, clocks, kinds);
      if (!tokens.equals(List.of(profile.capability()))) continue;
      if (profile.supports(Domain.EVENT_TIME)
          && requirements.time().domain() != EventContract.TimeDomain.EVENT_TIME)
        throw new IllegalArgumentException("MANAGED_EVENT_TIME_REQUIRED");
      if (!available.containsAll(caps)) throw new IllegalArgumentException("MANAGED_COMBINATION_MISSING");
      return profile;
    }
    throw new IllegalArgumentException("MANAGED_COMBINATION_MISMATCH");
  }
}
