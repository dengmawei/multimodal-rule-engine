package io.gewu.examples.mode;

import io.gewu.platform.contracts.FixedCalendar;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.Int32Value;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.Map;
import java.util.Set;

record ModeSettings(ConfigView config) {
  static final Set<String> CALENDAR_FIELDS =
      Set.of("analysisStartMillis", "analysisEndMillis", "calendarId", "coverageDomain");
  private static final long DAY_MILLIS = 86_400_000L;

  record Range(long start, long end) {
    long startOf(FixedCalendar.Period period) { return Math.max(start, period.startMillis()); }
    long endOf(FixedCalendar.Period period) { return Math.min(end, period.endMillis()); }
    boolean intersects(FixedCalendar.Period period) { return startOf(period) < endOf(period); }
  }

  Range range() {
    long start = number("analysisStartMillis");
    long end = number("analysisEndMillis");
    if (start >= end || Math.subtractExact(end, start) > 7 * DAY_MILLIS || end == Long.MAX_VALUE) {
      throw new IllegalArgumentException("MODE_ANALYSIS_RANGE_INVALID");
    }
    return new Range(start, end);
  }

  long validity() {
    long validity = number("validityMillis");
    if (validity < 1 || validity > DAY_MILLIS) throw new IllegalArgumentException("MODE_VALIDITY_INVALID");
    return validity;
  }

  Identity identity(String field) {
    if (config.field(field).value() instanceof TextValue text) return new Identity(text.value());
    throw new IllegalArgumentException("MODE_CONFIG_ID_REQUIRED");
  }

  ResourceSnapshot calendar(Map<Identity, ResourceSnapshot> resources) {
    var selected = resources.get(identity("calendarId"));
    if (selected == null || selected.kind() != ResourceSnapshot.Kind.CALENDAR
        || !selected.permittedActions().equals(Set.of("read"))) {
      throw new IllegalArgumentException("MODE_FIXED_CALENDAR_REQUIRED");
    }
    var fixed = FixedCalendar.read(selected.description());
    var range = range();
    long intervals = fixed.periods().stream().filter(range::intersects).count();
    if (!fixed.contentDigest().equals(selected.contentDigest()) || intervals < 1 || intervals > 16) {
      throw new IllegalArgumentException("MODE_FIXED_CALENDAR_INVALID");
    }
    return selected;
  }

  private long number(String field) {
    var value = config.field(field).value();
    if (value instanceof Int64Value integer) return integer.value();
    if (value instanceof Int32Value integer) return integer.value();
    if (value instanceof DecimalValue decimal) return decimal.value().longValueExact();
    throw new IllegalArgumentException("MODE_CONFIG_MILLISECONDS_REQUIRED");
  }
}
