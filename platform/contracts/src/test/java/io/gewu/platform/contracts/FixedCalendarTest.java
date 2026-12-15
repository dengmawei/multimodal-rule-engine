package io.gewu.platform.contracts;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FixedCalendarTest {
  @Test
  void preservesExplicitPeriodsAndHashesExactNormalizedBoundaries() {
    var first = period("night", new Int64Value(0), 28_800_000);
    var second = period("morning", new Int64Value(28_800_000), 57_600_000);
    var calendar = FixedCalendar.read(description(first, second));
    assertEquals("Asia/Shanghai", calendar.zoneId());
    assertEquals(List.of(new FixedCalendar.Period("night", 0, 28_800_000),
        new FixedCalendar.Period("morning", 28_800_000, 57_600_000)), calendar.periods());
    var decimalStart = period("night", new DecimalValue(new BigDecimal("0.0")), 28_800_000);
    assertEquals(calendar.contentDigest(), FixedCalendar.read(description(decimalStart, second)).contentDigest());
    assertNotEquals(calendar.contentDigest(),
        FixedCalendar.read(description(first, period("morning", new Int64Value(28_800_000), 57_600_001))).contentDigest());
  }

  @Test
  void rejectsOverlapReversedOrderDuplicatePeriodAndFractionalMilliseconds() {
    var first = period("night", new Int64Value(0), 10);
    assertThrows(IllegalArgumentException.class,
        () -> FixedCalendar.read(description(first, period("morning", new Int64Value(9), 20))));
    assertThrows(IllegalArgumentException.class,
        () -> FixedCalendar.read(description(period("morning", new Int64Value(10), 20), first)));
    assertThrows(IllegalArgumentException.class,
        () -> FixedCalendar.read(description(first, period("night", new Int64Value(10), 20))));
    assertThrows(IllegalArgumentException.class,
        () -> FixedCalendar.read(description(period("night", new DecimalValue(new BigDecimal("0.1")), 10))));
  }

  private static ObjectValue description(ObjectValue... periods) {
    return new ObjectValue(Map.of("zoneId", new TextValue("Asia/Shanghai"), "periods", new ListValue(List.of(periods))));
  }

  private static ObjectValue period(String id, PublicValue start, long end) {
    return new ObjectValue(Map.of("periodId", new TextValue(id), "startMillis", start, "endMillis", new Int64Value(end)));
  }
}
