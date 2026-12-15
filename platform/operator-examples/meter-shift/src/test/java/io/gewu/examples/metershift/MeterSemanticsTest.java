package io.gewu.examples.metershift;

import io.gewu.platform.contracts.FixedCalendar;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract.Address;
import io.gewu.platform.contracts.IntervalCoverageContract.Certainty;
import io.gewu.platform.contracts.IntervalCoverageContract.QuantityInterval;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.gewu.examples.metershift.MeterRecords.time;
import static org.junit.jupiter.api.Assertions.*;

class MeterSemanticsTest {
  private static final long MINUTE = 60_000L;
  private static final long START = 7 * 60 * MINUTE + 50 * MINUTE;
  private static final long SHIFT = 8 * 60 * MINUTE;
  private static final long END = 16 * 60 * MINUTE;
  private static final Address ADDRESS = new Address(new Identity("M1"), new Identity("meter-energy"));

  @Test void exactWrapResetAndNewBaselineProduceConfirmedAndUnknownIntervals() {
    var first = reading(START, "990", "1", 0);
    var boundary = reading(SHIFT, "998", "1", 0);
    var wrap = reading(SHIFT + 10 * MINUTE, "5", "1", 1);
    var reset = reading(SHIFT + 20 * MINUTE, "2", "2", null);
    var afterReset = reading(SHIFT + 30 * MINUTE, "6", "2", 0);

    assertEquals(8, pair(first, boundary).quantity().intValueExact());
    assertEquals(7, pair(boundary, wrap).quantity().intValueExact());
    assertEquals("RESET_MISSING_OLD_ENDPOINT", pair(wrap, reset).reason());
    assertNull(pair(wrap, reset).quantity());
    assertEquals(4, pair(reset, afterReset).quantity().intValueExact());
  }

  @Test void missingProofMultipleWrapsAndLongGapAreUnknown() {
    var start = reading(SHIFT, "998", "1", 0);
    assertEquals("AMBIGUOUS_WRAP", pair(start, reading(SHIFT + 10 * MINUTE, "5", "1", null)).reason());
    // 读数递增也不能排除期间发生回绕，缺少证明时不得把差值 1 计入已知用量。
    var increasing = pair(start, reading(SHIFT + 10 * MINUTE, "999", "1", null));
    assertEquals("AMBIGUOUS_WRAP", increasing.reason());
    assertNull(increasing.quantity());
    assertEquals("UNSUPPORTED_MULTIPLE_WRAPS", pair(start, reading(SHIFT + 10 * MINUTE, "5", "1", 2)).reason());
    assertEquals("COUNTER_GAP_EXCEEDS_LIMIT", pair(start, reading(SHIFT + 31 * MINUTE, "999", "1", 0)).reason());
  }

  @Test void shiftPreservesKnownAndUnknownAmountsAndOutOfRangeSeparately() {
    var first = new FixedCalendar.Period("first", 0, SHIFT);
    var second = new FixedCalendar.Period("second", SHIFT, END);
    var firstTotals = PeriodAmounts.empty().add(interval(START, SHIFT, "8", null), first);
    var secondTotals = PeriodAmounts.empty()
        .add(interval(SHIFT, SHIFT + 10 * MINUTE, "7", null), second)
        .add(interval(SHIFT + 10 * MINUTE, SHIFT + 20 * MINUTE, null, "RESET_MISSING_OLD_ENDPOINT"), second)
        .add(interval(SHIFT + 20 * MINUTE, SHIFT + 30 * MINUTE, "4", null), second)
        .add(interval(SHIFT + 30 * MINUTE, END, "14", null), second);

    assertEquals(8, firstTotals.known().intValueExact());
    assertEquals(0, firstTotals.unknownMillis());
    assertEquals(25, secondTotals.known().intValueExact());
    assertEquals(10 * MINUTE, secondTotals.unknownMillis());
    assertEquals(List.of(new PeriodAmounts.Range(SHIFT + 10 * MINUTE, SHIFT + 20 * MINUTE,
        "RESET_MISSING_OLD_ENDPOINT")), secondTotals.unknown());
  }

  @Test void exactModeKeepsCrossBoundaryQuantityUnassigned() {
    var first = new FixedCalendar.Period("first", 0, SHIFT);
    var second = new FixedCalendar.Period("second", SHIFT, END);
    var cross = interval(START, SHIFT + 10 * MINUTE, "20", null);
    var before = PeriodAmounts.empty().add(cross, first);
    var after = PeriodAmounts.empty().add(cross, second);

    for (var period : List.of(before, after)) {
      assertEquals(0, period.known().intValueExact());
      assertEquals(10 * MINUTE, period.unknownMillis());
      assertEquals(20, period.unallocated().get(0).quantity().intValueExact());
      assertEquals(cross.intervalId(), period.unallocated().get(0).intervalId());
    }
  }

  private static MeterCalculation.Reading reading(long time, String value, String generation, Integer wraps) {
    return new MeterCalculation.Reading(time, new BigDecimal(value), generation, wraps, null);
  }

  private static MeterCalculation.Delta pair(MeterCalculation.Reading a, MeterCalculation.Reading b) {
    return MeterCalculation.between(a, b, new BigDecimal("1000"), 30 * MINUTE);
  }

  private static QuantityInterval interval(long start, long end, String quantity, String reason) {
    var amount = quantity == null ? null : new BigDecimal(quantity).setScale(6);
    return new QuantityInterval(ADDRESS, time(end), new Identity("interval-" + start), time(start), time(end),
        amount == null ? Certainty.UNKNOWN : Certainty.KNOWN, amount, "kWh", reason);
  }
}
