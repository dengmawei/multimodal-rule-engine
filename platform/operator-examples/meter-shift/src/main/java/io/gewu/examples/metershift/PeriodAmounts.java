package io.gewu.examples.metershift;

import io.gewu.platform.contracts.FixedCalendar.Period;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract.Certainty;
import io.gewu.platform.contracts.IntervalCoverageContract.QuantityInterval;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static io.gewu.examples.metershift.MeterRecords.millis;

/** 同班累计量与缺口各自保留。一个跨界量的稳定身份可在两个班次报告中用于关联。 */
record PeriodAmounts(BigDecimal known, List<Range> unknown, List<Unallocated> unallocated) {
  private static final int MAX_DETAILS = 48;

  PeriodAmounts {
    unknown = List.copyOf(unknown);
    unallocated = List.copyOf(unallocated);
  }

  static PeriodAmounts empty() {
    return new PeriodAmounts(BigDecimal.ZERO.setScale(6), List.of(), List.of());
  }

  record Range(long start, long end, String reason) {}

  record Unallocated(Identity intervalId, long start, long end, BigDecimal quantity) {}

  PeriodAmounts add(QuantityInterval interval, Period period) {
    long start = millis(interval.start());
    long end = millis(interval.end());
    long from = Math.max(period.startMillis(), start);
    long to = Math.min(period.endMillis(), end);
    if (from >= to) return this;
    if (interval.certainty() == Certainty.UNKNOWN) {
      return new PeriodAmounts(known, appendGap(new Range(from, to, interval.reason())), unallocated);
    }
    if (from == start && to == end) {
      return new PeriodAmounts(known.add(interval.quantity()), unknown, unallocated);
    }

    // 缺班次边界读数时不能拆分已测量量。保留整段证据，班次交叠部分记为未分配。
    var evidence = new ArrayList<>(unallocated);
    evidence.add(new Unallocated(interval.intervalId(), start, end, interval.quantity()));
    requireSize(evidence);
    return new PeriodAmounts(known, appendGap(new Range(from, to, "CROSS_BOUNDARY_UNALLOCATED")), evidence);
  }

  long unknownMillis() {
    long sum = 0;
    for (var range : unknown) {
      sum = Math.addExact(sum, Math.subtractExact(range.end(), range.start()));
    }
    return sum;
  }

  private List<Range> appendGap(Range range) {
    var ranges = new ArrayList<>(unknown);
    if (!ranges.isEmpty()) {
      var last = ranges.get(ranges.size() - 1);
      if (last.end() == range.start() && last.reason().equals(range.reason())) {
        ranges.set(ranges.size() - 1, new Range(last.start(), range.end(), range.reason()));
        return ranges;
      }
    }
    ranges.add(range);
    requireSize(ranges);
    return ranges;
  }

  private static void requireSize(List<?> details) {
    if (details.size() > MAX_DETAILS) throw new IllegalStateException("INTERVAL_PERIOD_DETAILS_LIMIT");
  }
}
