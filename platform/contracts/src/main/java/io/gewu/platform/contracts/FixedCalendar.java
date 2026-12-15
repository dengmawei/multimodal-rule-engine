package io.gewu.platform.contracts;

import io.gewu.platform.contracts.PublicValue.*;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 日历原件保存时区和每个班次的绝对边界。跨进程读取不再依据墙钟或重新计算本地班次。 */
public record FixedCalendar(String zoneId, List<Period> periods) {
  public static final int MAX_PERIODS = 1_024;

  public FixedCalendar {
    zoneId = ZoneId.of(zoneId).getId();
    periods = List.copyOf(periods);
    if (periods.isEmpty() || periods.size() > MAX_PERIODS) throw invalid("FIXED_CALENDAR_PERIOD_LIMIT");

    var ids = new HashSet<String>();
    Period previous = null;
    for (var current : periods) {
      if ((previous != null && current.startMillis() < previous.endMillis()) || !ids.add(current.periodId())) {
        throw invalid("FIXED_CALENDAR_ORDER_OR_ID_INVALID");
      }
      previous = current;
    }
  }

  public record Period(String periodId, long startMillis, long endMillis) {
    public Period {
      new Identity(periodId);
      if (startMillis >= endMillis) throw invalid("FIXED_CALENDAR_PERIOD_INVALID");
    }
  }

  public static FixedCalendar read(ObjectValue descriptor) {
    var fields = descriptor.values();
    if (!fields.keySet().equals(Set.of("zoneId", "periods")) || !(fields.get("zoneId") instanceof TextValue zone)
        || !(fields.get("periods") instanceof ListValue declared) || declared.values().size() > MAX_PERIODS) {
      throw invalid("FIXED_CALENDAR_DESCRIPTOR_INVALID");
    }

    var periods = new ArrayList<Period>();
    for (var item : declared.values()) {
      if (!(item instanceof ObjectValue period) || !period.values().keySet().equals(Set.of("periodId", "startMillis", "endMillis"))
          || !(period.values().get("periodId") instanceof TextValue id)) {
        throw invalid("FIXED_CALENDAR_PERIOD_INVALID");
      }
      periods.add(new Period(id.value(), exactMillis(period.values().get("startMillis")),
          exactMillis(period.values().get("endMillis"))));
    }
    return new FixedCalendar(zone.value(), periods);
  }

  public PackageDigest contentDigest() {
    var canonical = new StringBuilder("fixed-calendar-content-v1\n").append(zoneId).append('\n');
    for (var period : periods) {
      canonical.append(period.periodId()).append('\n').append(period.startMillis()).append('\n')
          .append(period.endMillis()).append('\n');
    }
    return PackageDigest.ofBytes(canonical.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static long exactMillis(PublicValue value) {
    try {
      if (value instanceof Int64Value integer) return integer.value();
      if (value instanceof Int32Value integer) return integer.value();
      if (value instanceof DecimalValue decimal) return decimal.value().longValueExact();
    } catch (ArithmeticException invalid) {
      throw invalid("FIXED_CALENDAR_MILLISECOND_REQUIRED");
    }
    throw invalid("FIXED_CALENDAR_MILLISECOND_REQUIRED");
  }

  private static IllegalArgumentException invalid(String code) { return new IllegalArgumentException(code); }
}
