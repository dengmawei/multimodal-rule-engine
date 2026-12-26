package io.gewu.platform.contracts;

import static io.gewu.platform.contracts.ProductionCalendar.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CalendarSegmentTest {
  private static final AssetResourceRef REF = new AssetResourceRef(new Identity("plant"),
      AssetResourceRef.Kind.PRODUCTION_CALENDAR, new Identity("annual"), new Revision("7"));
  private static final String ZONE = "Asia/Shanghai";
  private static final long HOUR = 3_600_000L;
  private static final LocalDate FIRST = LocalDate.of(2026, 1, 1);

  private static ProductionCalendar annual() {
    var days = new ArrayList<Day>();
    for (LocalDate date = FIRST; date.getYear() == 2026; date = date.plusDays(1)) {
      var start = date.atTime(8, 0).atZone(ZoneId.of(ZONE));
      var shifts = new ArrayList<Shift>();
      for (int j = 0; j < 3; j++) {
        shifts.add(new Shift(new Identity("shift" + j), "班次" + j, Kind.SHIFT,
            start.plusHours(j * 8L).toInstant().toEpochMilli(),
            start.plusHours((j + 1) * 8L).toInstant().toEpochMilli()));
      }
      days.add(new Day(date, false, shifts));
    }
    return new ProductionCalendar(REF, ZONE, LocalTime.of(8, 0), days, List.of());
  }

  // 独立预期以 UTC 零点为原点，不调用日历展开或定位方法。
  private static List<FixedCalendar.Period> expected() {
    long origin = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    var periods = new ArrayList<FixedCalendar.Period>();
    for (int i = 0; i < 1095; i++) {
      long start = origin + i * 8 * HOUR;
      periods.add(new FixedCalendar.Period(FIRST.plusDays(i / 3) + "." + i % 3, start, start + 8 * HOUR));
    }
    return periods;
  }

  private static CalendarSegment part(String id, List<FixedCalendar.Period> periods) {
    return CalendarSegment.of(REF, new Identity(id), new FixedCalendar(ZONE, periods));
  }

  @Test void joinsTheWholeYearByIdentityAndAbsoluteTimeWithoutChangingLegacyLimit() {
    var calendar = annual();
    var all = expected();
    assertEquals(1095, calendar.periods().size());
    var first = part("spring", all.subList(0, 900));
    var last = part("winter", all.subList(900, 1095));
    assertEquals(900, first.calendar().periods().size());
    assertEquals(195, last.calendar().periods().size());
    assertEquals(first.endMillis(), last.startMillis());
    assertEquals(1793145600000L, last.startMillis());
    assertEquals("sha256:0e2a9d1ad9df155eae92b414a6999165a11e9a4d3b9a7251c822ccf250333b91",
        first.contentDigest().value());
    assertEquals("sha256:0f46cd3223b4ca088e1e21886018a5a8b43cab06cb00073b820d14baee6e4138",
        last.contentDigest().value());
    assertEquals(all.get(899), calendar.at(View.SHIFT, first.endMillis() - 1).orElseThrow().period());
    assertEquals(all.get(900), calendar.at(View.SHIFT, first.endMillis()).orElseThrow().period());
    assertEquals(all, CalendarSegment.verifyCoverage(calendar, List.of(first, first, last, first)));

    var limit = part("limit", all.subList(0, 1024));
    assertEquals(1024, limit.calendar().periods().size());
    assertEquals(all, CalendarSegment.verifyCoverage(calendar,
        List.of(limit, part("rest", all.subList(1024, all.size())))));
    assertEquals("FIXED_CALENDAR_PERIOD_LIMIT", assertThrows(IllegalArgumentException.class,
        () -> part("large", all.subList(0, 1025))).getMessage());
  }

  @Test void detectsAbsentReorderedMixedAndChangedSegmentsAtTheirBoundary() {
    var calendar = annual();
    var all = expected();
    var a = part("a", all.subList(0, 900));
    var b = part("b", all.subList(900, all.size()));
    var next = new AssetResourceRef(REF.spaceId(), REF.kind(), REF.resourceId(), new Revision("8"));

    rejects(calendar, "SEGMENT_MISSING", "/segments/1/startMillis", a);
    rejects(calendar, "CALENDAR_GAP", "/segments/0/startMillis", b);
    rejects(calendar, "CALENDAR_GAP", "/segments/1/startMillis", a, part("c", all.subList(901, all.size())));
    rejects(calendar, "CALENDAR_OVERLAP", "/segments/1/startMillis", a, part("c", all.subList(899, all.size())));
    rejects(calendar, "SEGMENT_VERSION_MISMATCH", "/segments/1/ref", a,
        CalendarSegment.of(next, b.segmentId(), b.calendar()));
    rejects(calendar, "SEGMENT_CONFLICT", "/segments/1/contentDigest", a, part("a", all.subList(0, 899)));
    rejects(calendar, "SEGMENT_ZONE_MISMATCH", "/segments/1/calendar/zoneId", a,
        CalendarSegment.of(REF, b.segmentId(), new FixedCalendar("UTC", b.calendar().periods())));

    var first = all.get(0);
    var changed = new FixedCalendar.Period("different", first.startMillis(), first.endMillis());
    rejects(calendar, "INCOMPLETE_OR_CHANGED_PERIOD", "/segments/0/calendar/periods/0",
        part("renamed", List.of(changed)));
    var gap = assertThrows(PointContractException.class,
        () -> part("gap", List.of(first, all.get(2))));
    assertEquals("/calendar/periods/1/startMillis", gap.pointer());
  }

  @Test void contiguousFragmentsCannotReplaceOneCompleteNight() {
    var all = expected();
    var night = all.get(2);
    long split = night.startMillis() + HOUR;
    var left = part("left", List.of(all.get(0), all.get(1),
        new FixedCalendar.Period(night.periodId(), night.startMillis(), split)));
    var right = part("right", List.of(new FixedCalendar.Period("tail", split, night.endMillis())));
    assertEquals(left.endMillis(), right.startMillis());
    rejects(annual(), "INCOMPLETE_OR_CHANGED_PERIOD", "/segments/0/calendar/periods/2", left, right);
  }

  private static void rejects(ProductionCalendar calendar, String code, String pointer, CalendarSegment... parts) {
    var failure = assertThrows(PointContractException.class,
        () -> CalendarSegment.verifyCoverage(calendar, List.of(parts)));
    assertEquals(code, failure.code());
    assertEquals(pointer, failure.pointer());
  }

  @Test void realZoneRequiresValidDisambiguationAndUsesElapsedTime() {
    var zone = ZoneId.of("America/New_York");
    var gap = LocalDateTime.parse("2026-03-08T02:30");
    var overlap = LocalDateTime.parse("2026-11-01T01:30");
    assertEquals("NONEXISTENT_LOCAL_TIME", assertThrows(PointContractException.class,
        () -> boundary(zone, gap, ZoneOffset.ofHours(-5))).code());
    assertEquals("AMBIGUOUS_LOCAL_TIME", assertThrows(PointContractException.class,
        () -> boundary(zone, overlap, null)).code());
    assertEquals("INVALID_ZONE_OFFSET", assertThrows(PointContractException.class,
        () -> boundary(zone, overlap, ZoneOffset.UTC)).code());

    long early = boundary(zone, overlap, ZoneOffset.ofHours(-4));
    long late = boundary(zone, overlap, ZoneOffset.ofHours(-5));
    assertEquals(Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(), early);
    assertEquals(HOUR, late - early);
    var before = new Day(overlap.toLocalDate().minusDays(1), false, List.of(new Shift(
        new Identity("before"), "前一日", Kind.SHIFT, boundary(zone, overlap.minusDays(1), null), early)));
    var after = new Day(overlap.toLocalDate(), false, List.of(new Shift(
        new Identity("after"), "当日", Kind.SHIFT, late, boundary(zone, overlap.plusDays(1), null))));
    var conflict = assertThrows(PointContractException.class, () -> new ProductionCalendar(
        REF, zone.getId(), overlap.toLocalTime(), List.of(before, after), List.of()));
    assertEquals("CALENDAR_GAP", conflict.code());
    assertEquals("/days/1/shifts/0/startMillis", conflict.pointer());

    for (var transition : List.of(gap, overlap)) {
      var date = transition.toLocalDate();
      long start = boundary(zone, date.atStartOfDay(), null);
      long end = boundary(zone, date.plusDays(1).atStartOfDay(), null);
      var shift = new Shift(new Identity("all"), "整日", Kind.SHIFT, start, end);
      var calendar = new ProductionCalendar(REF, zone.getId(), LocalTime.MIDNIGHT,
          List.of(new Day(date, false, List.of(shift))), List.of());
      assertEquals((date.getMonthValue() == 3 ? 23 : 25) * HOUR, end - start);
      assertEquals(calendar.periods().get(0), calendar.at(View.SHIFT, end - 1).orElseThrow().period());
    }
  }
}
