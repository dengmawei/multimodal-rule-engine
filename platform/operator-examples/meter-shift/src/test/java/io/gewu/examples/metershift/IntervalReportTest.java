package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.IntervalCoverageContract.*;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.ReportHost.*;
import static io.gewu.platform.contracts.ProductionCalendar.View.SHIFT;
import static io.gewu.platform.contracts.ProductionCalendar.View.NATURAL_DAY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class IntervalReportTest {
  static String hash(String parts) { return PackageDigest.ofBytes(parts.getBytes(UTF_8)).value().substring(7); }
  static final Address ADDRESS = new Address(id("M01"), id("meter-" + hash("plant\nworkshop\n1\nIMPORT\nreading")));

  static OutputRecord quantity(long start, long end, String value) {
    var intervalId = id("interval-" + hash(ADDRESS.coverageDomain().value() + "\nM01\n" + start + "\n" + end));
    return interval(new QuantityInterval(ADDRESS, time(end), intervalId, time(start), time(end),
        value == null ? Certainty.UNKNOWN : Certainty.KNOWN,
        value == null ? null : new BigDecimal(value).setScale(6), "kWh", value == null ? "MISSING_TERMINAL" : null));
  }

  static OutputRecord through(long end) {
    return boundary(new CoverageBoundary(ADDRESS, time(end), time(end)));
  }

  static void accept(ReportHost host, long start, long end, String value) {
    host.send(quantity(start, end, value), end);
    host.send(through(end), end);
  }

  @Test void minuteIntervalsIncludeMaintenanceAndDoNotRetainEverySample() {
    try (var h = new ReportHost(SHIFT, 0, standard())) {
      for (int i = 0; i < 480; i++) {
        accept(h, i * MINUTE, (i + 1) * MINUTE, "0.125");
        if (i == 223) h.recover();
      }
      assertEquals(2, h.frame.states().size());
      h.fire(ReportHost.SHIFT);
      var first = h.rows("periodFinal").get(0);
      assertEquals(480 * MINUTE, number(first, "coveredMillis"));
      assertEquals(new BigDecimal("60.000000"), amount(first, "totalQuantity"));
      assertEquals(1, h.frame.states().size());
      h.fire(ReportHost.SHIFT * 2);
      var empty = h.rows("periodFinal").get(1);
      assertEquals("UNAVAILABLE", string(empty, "completeness"));
      assertNull(amount(empty, "knownQuantity"));
      assertNull(amount(empty, "totalQuantity"));
    }
  }

  @Test void fullYearWithRepeatedSegmentHandoffAndRecovery() {
    var year = calendar(365);
    var first = segment(year, 0, 900);
    var second = segment(year, 900, 1095);
    var assets = resources(year, first, first, second, second);
    try (var h = new ReportHost(SHIFT, 0, assets)) {
      for (int i = 0; i < 1095; i++) {
        long at = i * ReportHost.SHIFT;
        accept(h, at, at + ReportHost.SHIFT, "1");
        if (i == 899 || i == 900) {
          h.recover();
          accept(h, at, at + ReportHost.SHIFT, "1");
        }
        h.fire(at + ReportHost.SHIFT);
      }
      var rows = h.rows("periodFinal");
      assertEquals(1095, rows.size());
      assertEquals(1095, rows.stream().map(r -> string(r, "resultId")).distinct().count());
      assertTrue(rows.stream().allMatch(r -> new BigDecimal("1.000000").equals(amount(r, "totalQuantity"))));
      assertTrue(h.frame.timers().isEmpty());
      assertThrows(IllegalArgumentException.class, () -> accept(h, 365 * DAY, 365 * DAY + 1, "1"));
    }
    assertThrows(PointContractException.class, () -> resolve(config(SHIFT, 0), resources(year, first)));
    assertThrows(PointContractException.class, () -> resolve(config(SHIFT, 0), resources(year, second, first)));
  }

  @Test void oneUnallocatedSourceAcrossThreePeriodsOrProvenZero() {
    for (var value : List.of("0", "20")) {
      try (var h = new ReportHost(SHIFT, DAY, standard())) {
        accept(h, 0, DAY, value);
        h.recover();
        accept(h, 0, DAY, value);
        for (int i = 1; i <= 3; i++) h.fire(DAY + i * ReportHost.SHIFT);
        var evidence = h.rows("intervalEvidence");
        assertEquals(value.equals("0") ? 0 : 1, evidence.size());
        assertEquals(3, h.rows("periodFinal").size());
        for (var row : h.rows("periodFinal")) {
          if (value.equals("0")) {
            assertEquals(new BigDecimal("0.000000"), amount(row, "totalQuantity"));
          } else {
            assertNull(amount(row, "knownQuantity"));
            var gap = (ObjectValue) list(row, "gaps").get(0);
            assertEquals(string(evidence.get(0), "intervalId"), string(gap, "intervalId"));
            assertEquals(ReportHost.SHIFT, number(gap, "end") - number(gap, "start"));
          }
        }
      }
    }
  }

  @Test void reliableCutoffOrderAllowsQueuedWorkAndLongerWait() {
    for (long delay : List.of(5 * MINUTE, 15 * MINUTE)) {
      try (var h = new ReportHost(SHIFT, delay, standard())) {
        long end = 480 * MINUTE;
        accept(h, 0, 470 * MINUTE, "80");
        h.recover();
        // 接管顺序在截止动作前，内部排队到 08:06 才计算。不能仅按回调时钟丢弃。
        h.send(quantity(470 * MINUTE, end, "6"), end + 6 * MINUTE);
        h.send(through(end), end + 6 * MINUTE);
        h.fire(end + Math.max(delay, 6 * MINUTE));
        assertEquals(new BigDecimal("86.000000"), amount(h.rows("periodFinal").get(0), "totalQuantity"));
        assertTrue(h.rows("intervalEvidence").isEmpty());
      }
    }
  }

  @Test void delayedClosureKeepsOneReferenceAndBothTenMinuteGaps() {
    try (var h = new ReportHost(SHIFT, 15 * MINUTE, standard())) {
      accept(h, 0, 470 * MINUTE, "80");
      accept(h, 470 * MINUTE, 490 * MINUTE, "20");
      h.recover();
      h.fire(495 * MINUTE);
      accept(h, 490 * MINUTE, 960 * MINUTE, "100");
      h.fire(975 * MINUTE);
      assertEquals(1, h.rows("intervalEvidence").size());
      var source = h.rows("intervalEvidence").get(0);
      assertEquals(List.of(text("1970-01-01.0"), text("1970-01-01.1")), list(source, "periodIds"));
      for (var row : h.rows("periodFinal")) {
        var gap = (ObjectValue) list(row, "gaps").get(0);
        assertEquals(string(source, "intervalId"), string(gap, "intervalId"));
        assertEquals(10 * MINUTE, number(gap, "end") - number(gap, "start"));
        assertEquals(470 * MINUTE, number(row, "coveredMillis"));
        assertNull(amount(row, "totalQuantity"));
      }
    }
  }

  @Test void replacementDayUsesActualThirteenAndElevenHoursAndSeparatesUnscheduledUsage() {
    var normal = calendar(2);
    long handover = 780 * MINUTE;
    var dates = List.of(new Day(java.time.LocalDate.EPOCH, true, List.of(
        new Shift(id("day"), "白班", Kind.SHIFT, 0, handover),
        new Shift(id("night"), "夜班", Kind.SHIFT, handover, DAY))),
        new Day(java.time.LocalDate.EPOCH.plusDays(1), true, List.of(
            new Shift(id("idle"), "未排班", Kind.UNSCHEDULED, DAY, DAY * 2))));
    var changed = new ProductionCalendar(REF, "UTC", normal.cutover(), dates, normal.maintenance());
    var assets = resources(changed, segment(changed, 0, 2), segment(changed, 2, 3));
    try (var shift = new ReportHost(SHIFT, 0, assets);
         var daily = new ReportHost(View.PRODUCTION_DAY, 0, assets)) {
      for (var h : List.of(shift, daily)) {
        accept(h, 0, handover, "13");
        h.fire(handover);
        accept(h, handover, DAY, "11");
        h.fire(DAY);
        h.recover();
        accept(h, DAY, 2 * DAY, "3");
        h.fire(2 * DAY);
      }
      var periods = shift.rows("periodFinal");
      assertEquals(780 * MINUTE, number(periods.get(0), "coveredMillis"));
      assertEquals(660 * MINUTE, number(periods.get(1), "coveredMillis"));
      assertEquals("UNSCHEDULED", string(periods.get(2), "periodKind"));
      assertEquals(new BigDecimal("24.000000"), amount(daily.rows("periodFinal").get(0), "totalQuantity"));
      assertEquals(new BigDecimal("3.000000"), amount(daily.rows("periodFinal").get(1), "totalQuantity"));
    }
  }

  @Test void seededMeterMayHaveNoRightEndpointEvenAfterRecovery() {
    try (var h = new ReportHost(SHIFT, 0, standard())) {
      h.send(through(0), 0);
      h.recover();
      h.fire(ReportHost.SHIFT);
      assertNull(amount(h.rows("periodFinal").get(0), "knownQuantity"));
      accept(h, 0, ReportHost.SHIFT, "4");
      assertEquals("AFTER_CUTOFF", string(h.rows("intervalEvidence").get(0), "category"));
      assertNull(amount(h.rows("periodFinal").get(0), "knownQuantity"));
    }
  }

  @Test void detailOverflowDoesNotDestroyOriginalProof() {
    try (var h = new ReportHost(SHIFT, 0, standard())) {
      for (int i = 0; i < 48; i++) accept(h, i * MINUTE, (i + 1) * MINUTE, null);
      var original = h.frame;
      var error = assertThrows(IllegalStateException.class, () -> accept(h, 48 * MINUTE, 49 * MINUTE, null));
      assertEquals("REPORT_GAP_LIMIT", error.getMessage());
      assertSame(original, h.frame);
      assertEquals(48, h.results.size());
      h.recover();
      h.fire(480 * MINUTE);
      var gaps = list(h.rows("periodFinal").get(0), "gaps");
      assertEquals(49, gaps.size());
      assertEquals("MISSING_RIGHT_ENDPOINT", string((ObjectValue) gaps.get(48), "reason"));
    }
  }

  @Test void segmentLimitAndReplayOrIdentityConflictAreAtomic() {
    var days = calendar(6);
    try (var h = new ReportHost(SHIFT, 0, resources(days, segment(days, 0, 18)))) {
      var original = h.frame;
      assertEquals("REPORT_SPAN_LIMIT", assertThrows(IllegalStateException.class,
          () -> accept(h, 0, DAY * 6, "77")).getMessage());
      assertSame(original, h.frame);
      assertTrue(h.results.isEmpty());
      accept(h, 0, MINUTE, "1");
      accept(h, MINUTE, 2 * MINUTE, "2");
      h.recover();
      accept(h, 0, MINUTE, "1");
      assertThrows(IllegalArgumentException.class, () -> accept(h, 0, MINUTE, "2"));
      assertThrows(IllegalArgumentException.class, () -> accept(h, 0, 2 * MINUTE, "3"));
      assertThrows(IllegalArgumentException.class, () -> accept(h, MINUTE, 3 * MINUTE, "2"));
      assertThrows(IllegalArgumentException.class, () -> h.send(through(3 * MINUTE), 3 * MINUTE));
      h.send(quantity(2 * MINUTE, 3 * MINUTE, "3"), 3 * MINUTE);
      assertThrows(IllegalStateException.class, () -> h.fire(480 * MINUTE));
      h.send(through(3 * MINUTE), 3 * MINUTE);
      h.fire(480 * MINUTE);
      assertEquals(new BigDecimal("6.000000"), amount(h.rows("periodFinal").get(0), "knownQuantity"));
    }
  }

  @Test void deniedBindingsAndUnsupportedInputs() {
    var assets = standard();
    var valid = config(SHIFT, 0);
    for (String bad : List.of(valid.replace("IMPORT", "NET"), valid.replace("kWh", "m3"),
        valid.replace("TIMELY", "STRICT"), valid.replace("line", "other"), valid.replace("\"3\"", "\"4\"")))
      assertThrows(IllegalArgumentException.class, () -> resolve(bad, assets));
    var node = resolve(valid, assets);
    var alternate = calendar(2);
    assertThrows(IllegalArgumentException.class, () -> new ReportHost(node, new IntervalReport.Factory(),
        resources(alternate, segment(alternate, 0, 6))));
    assertThrows(IllegalArgumentException.class, () -> new ReportPlanner().resolve(null, node.canonicalConfig(),
        inputs(ReportPlanner.OUTPUT)));

    try (var h = new ReportHost(SHIFT, 0, assets)) {
      var original = quantity(0, MINUTE, "1");
      for (String field : List.of("unit", "coverageDomain", "intervalId")) {
        var fields = new HashMap<>(original.payload().values());
        fields.put(field, text("other"));
        var bad = output("quantityInterval", KEY, time(MINUTE), object(fields), "GOOD");
        assertThrows(IllegalArgumentException.class, () -> h.send(bad, MINUTE));
      }
    }
  }

  @Test void publishedNightShiftCrossesMidnightButNotProductionDate() throws Exception {
    var path = Path.of("../../contract-json/src/test/resources/metering-calendar/v1");
    var scope = new AssetResourceRef.ReadScope(REF.spaceId(), Set.of(REF));
    var calendar = CODEC.readCalendar(Files.readString(path.resolve("calendar-v3.json")), REF, scope);
    var segments = new CalendarSegment[3];
    for (int i = 0; i < 3; i++)
      segments[i] = CODEC.readSegment(Files.readString(path.resolve("part" + i + ".json")), REF, scope);
    var assets = resources(calendar, segments);
    long start = 1768608000000L;
    for (var view : View.values()) {
      try (var h = new ReportHost(view, 15 * MINUTE, assets)) {
        accept(h, start, start + 720 * MINUTE, "35");
        if (view == SHIFT) h.fire(start + 735 * MINUTE);
        accept(h, start + 720 * MINUTE, start + 950 * MINUTE, "8");
        accept(h, start + 950 * MINUTE, start + 970 * MINUTE, "20");
        h.recover();
        if (view == NATURAL_DAY) h.fire(start + 975 * MINUTE);
        accept(h, start + 970 * MINUTE, start + DAY, "12");
        h.fire(start + DAY + 15 * MINUTE);
        var rows = h.rows("periodFinal");
        if (view == NATURAL_DAY) {
          assertEquals(1, h.rows("intervalEvidence").size());
          assertNull(amount(rows.get(0), "totalQuantity"));
        } else {
          assertTrue(h.rows("intervalEvidence").isEmpty());
          var last = rows.get(rows.size() - 1);
          assertEquals("2026-01-17", string(last, "date"));
          assertEquals(new BigDecimal(view == SHIFT ? "40.000000" : "75.000000"), amount(last, "totalQuantity"));
        }
      }
    }
  }
}
