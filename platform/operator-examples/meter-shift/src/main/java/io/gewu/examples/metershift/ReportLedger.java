package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.IntervalCoverageContract.QuantityInterval;
import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.*;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.ReportCalendar.digest;

/** 连续前缀保证片段不重叠。正常区间只增长合计与时长，异常保留可定位的引用。 */
record ReportLedger(BigDecimal quantity, long covered, List<PublicValue> gaps) {
  static final int MAX_GAPS = 48;
  static final int MAX_PERIODS_PER_INTERVAL = 16;
  private static final int RECEIPTS = 24;

  /** 宿主负责更早位置的原批查证。近端重试只接受同身份同内容，前缀以外的历史输入拒绝推进。 */
  record Position(long next, long explained, long closed, List<PublicValue> receipts) {
    static Position load(FieldValue field, long start) {
      if (!field.present()) return new Position(start, start, start, List.of());
      var value = (ObjectValue) field.value();
      return new Position(number(value, "next"), number(value, "explained"), number(value, "closed"),
          list(value, "receipts"));
    }

    Position accept(QuantityInterval interval, long horizon) {
      long start = millis(interval.start());
      long end = millis(interval.end());
      var address = interval.address();
      var id = "interval-" + digest(address.coverageDomain().value(), address.device().value(),
          Long.toString(start), Long.toString(end));
      if (!id.equals(interval.intervalId().value())) throw new IllegalArgumentException("REPORT_INTERVAL_ID");
      var fingerprint = text(id + ":" + digest(interval.certainty().name(),
          interval.quantity() == null ? interval.reason() : interval.quantity().toPlainString()));
      if (receipts.contains(fingerprint)) return this;
      if (receipts.stream().anyMatch(r -> ((TextValue) r).value().startsWith(id + ":")))
        throw new IllegalArgumentException("REPORT_INTERVAL_CONFLICT");
      if (start != explained || end > horizon) throw new IllegalArgumentException("REPORT_GAP_OVERLAP_OR_EXPIRY");
      if (closed != explained) throw new IllegalStateException("REPORT_BOUNDARY_REQUIRED");

      var recent = new ArrayList<>(receipts);
      if (recent.size() == RECEIPTS) recent.remove(0);
      recent.add(fingerprint);
      return new Position(next, end, closed, List.copyOf(recent));
    }

    Position close(long boundary) {
      if (boundary <= closed) return this;
      if (boundary != explained) throw new IllegalArgumentException("REPORT_BOUNDARY_WITHOUT_INTERVAL");
      return new Position(next, explained, boundary, receipts);
    }

    ObjectValue encode() {
      return object(Map.of("next", new Int64Value(next), "explained", new Int64Value(explained),
          "closed", new Int64Value(closed), "receipts", new ListValue(receipts)));
    }
  }

  static ReportLedger load(FieldValue field) {
    if (!field.present()) return new ReportLedger(BigDecimal.ZERO.setScale(6), 0, List.of());
    var value = (ObjectValue) field.value();
    return new ReportLedger(amount(value, "quantity"), number(value, "covered"), list(value, "gaps"));
  }

  ReportLedger add(long start, long end, BigDecimal amount) {
    var sum = quantity.add(amount);
    if (sum.precision() > IntervalCoverageContract.QUANTITY_TYPE.precision())
      throw new ArithmeticException("REPORT_QUANTITY_OVERFLOW");
    return new ReportLedger(sum, Math.addExact(covered, Math.subtractExact(end, start)), gaps);
  }

  ReportLedger gap(long start, long end, String reason, Identity ref) {
    if (start >= end) return this;
    // 48 条额度只计算原区间引用。定稿仍须能列出最多两个范围外边缘及一个缺右端尾段。
    if (ref != null && gaps.size() >= MAX_GAPS) throw new IllegalStateException("REPORT_GAP_LIMIT");
    var details = new ArrayList<>(gaps);
    var range = object(Map.of("start", new Int64Value(start), "end", new Int64Value(end),
        "reason", text(reason), "intervalId", ref == null ? NullValue.INSTANCE : text(ref.value())));
    if (!details.isEmpty() && end <= number((ObjectValue) details.get(0), "start")) details.add(0, range);
    else details.add(range);
    return new ReportLedger(quantity, covered, List.copyOf(details));
  }

  ObjectValue encode() {
    return object(Map.of("quantity", decimal(quantity), "covered", new Int64Value(covered), "gaps", new ListValue(gaps)));
  }
}
