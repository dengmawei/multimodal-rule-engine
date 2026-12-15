package io.gewu.examples.grid;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.Int32Value;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import java.util.Set;

/** 首期为固定有界网格，长度受单轮输出额度约束。 */
record GridDefinition(String id, long origin, long step, long start, long end) {
  static final Set<String> FIELDS = Set.of("gridId", "originMillis", "stepMillis", "startMillis", "endMillis");
  // 最大长度的设备、网格和来源身份同时出现时，终结轮次仍需满足 32 KiB 输出额度。
  private static final int MAX_SLOTS = 16;

  GridDefinition {
    new Identity(id);
    if (step < 1 || step > 86_400_000L || start >= end) {
      throw new IllegalArgumentException("GRID_RANGE_INVALID");
    }
    long duration = Math.subtractExact(end, start);
    if (Math.floorMod(start, step) != Math.floorMod(origin, step)
        || Math.floorDiv(duration - 1, step) >= MAX_SLOTS) {
      throw new IllegalArgumentException("GRID_START_OR_SLOT_BUDGET_INVALID");
    }
  }

  static GridDefinition read(ConfigView config) {
    return new GridDefinition(text(config, "gridId"), number(config, "originMillis"), number(config, "stepMillis"),
        number(config, "startMillis"), number(config, "endMillis"));
  }

  boolean contains(long time) {
    return time >= start && time < end && Math.floorMod(time, step) == Math.floorMod(origin, step);
  }

  long following(long time) {
    return Math.subtractExact(end, time) <= step ? end : Math.addExact(time, step);
  }

  static String text(ConfigView config, String key) {
    if (config.value().values().get(key) instanceof TextValue value) return new Identity(value.value()).value();
    throw new IllegalArgumentException("GRID_CONFIGURATION_TEXT_REQUIRED");
  }

  static long number(ConfigView config, String key) {
    PublicValue value = config.value().values().get(key);
    if (value instanceof Int64Value integer) return integer.value();
    if (value instanceof Int32Value integer) return integer.value();
    if (value instanceof DecimalValue decimal) return decimal.value().longValueExact();
    throw new IllegalArgumentException("GRID_CONFIGURATION_INTEGER_REQUIRED");
  }
}
