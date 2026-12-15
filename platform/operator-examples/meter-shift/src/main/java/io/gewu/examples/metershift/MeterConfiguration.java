package io.gewu.examples.metershift;

import io.gewu.platform.contracts.FixedCalendar;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

final class MeterConfiguration {
  static final Set<String> CALENDAR_SETTINGS =
      Set.of("analysisStartMillis", "analysisEndMillis", "coverageDomain", "calendarId");
  static final long MAX_GAP = 86_400_000L;
  private static final long MAX_REPORT_MILLIS = 7 * MAX_GAP;
  private static final int MAX_REPORT_PERIODS = 16;
  private final ConfigView values;

  MeterConfiguration(ConfigView values) {
    this.values = values;
  }

  record Range(long start, long end) {
    long startOf(FixedCalendar.Period period) { return Math.max(start, period.startMillis()); }
    long endOf(FixedCalendar.Period period) { return Math.min(end, period.endMillis()); }
    boolean intersects(FixedCalendar.Period period) { return startOf(period) < endOf(period); }
  }

  Range range() {
    long start = millis("analysisStartMillis");
    long end = millis("analysisEndMillis");
    if (end <= start || Math.subtractExact(end, start) > MAX_REPORT_MILLIS || end == Long.MAX_VALUE) {
      throw new IllegalArgumentException("INTERVAL_ANALYSIS_RANGE_INVALID");
    }
    return new Range(start, end);
  }

  long maxGap() {
    long gap = millis("maxGapMillis");
    if (gap <= 0 || gap > MAX_GAP) throw new IllegalArgumentException("METER_GAP_LIMIT_INVALID");
    return gap;
  }

  BigDecimal modulus() {
    var raw = values.field("modulus").value();
    BigDecimal value;
    if (raw instanceof Int32Value integer) {
      value = BigDecimal.valueOf(integer.value());
    } else if (raw instanceof Int64Value integer) {
      value = BigDecimal.valueOf(integer.value());
    } else if (raw instanceof DecimalValue decimal) {
      value = decimal.value();
    } else {
      throw new IllegalArgumentException("METER_MODULUS_INVALID");
    }

    value = value.setScale(6);
    if (value.signum() <= 0 || value.precision() > MeterContracts.READING.precision()) {
      throw new IllegalArgumentException("METER_MODULUS_INVALID");
    }
    return value;
  }

  Identity identity(String name) {
    if (values.field(name).value() instanceof TextValue text) return new Identity(text.value());
    throw new IllegalArgumentException("INTERVAL_CONFIG_ID_REQUIRED");
  }

  CalendarBinding calendar(Map<Identity, ResourceSnapshot> resources) {
    var snapshot = resources.get(identity("calendarId"));
    if (snapshot == null || snapshot.kind() != ResourceSnapshot.Kind.CALENDAR
        || !snapshot.permittedActions().contains("read")) {
      throw new IllegalArgumentException("INTERVAL_FIXED_CALENDAR_REQUIRED");
    }

    var frozenCalendar = FixedCalendar.read(snapshot.description());
    if (!frozenCalendar.contentDigest().equals(snapshot.contentDigest())) {
      throw new IllegalArgumentException("INTERVAL_CALENDAR_DIGEST_MISMATCH");
    }

    var scope = range();
    long periodCount = frozenCalendar.periods().stream().filter(scope::intersects).count();
    if (periodCount == 0 || periodCount > MAX_REPORT_PERIODS) {
      throw new IllegalArgumentException("INTERVAL_CALENDAR_REPORT_PERIOD_LIMIT");
    }
    return new CalendarBinding(snapshot, frozenCalendar);
  }

  private long millis(String name) {
    var raw = values.field(name).value();
    if (raw instanceof Int64Value integer) return integer.value();
    if (raw instanceof Int32Value integer) return integer.value();
    if (raw instanceof DecimalValue decimal) return decimal.value().longValueExact();
    throw new IllegalArgumentException("INTERVAL_CONFIG_MILLISECONDS_REQUIRED");
  }

  record CalendarBinding(ResourceSnapshot snapshot, FixedCalendar calendar) {}
}
