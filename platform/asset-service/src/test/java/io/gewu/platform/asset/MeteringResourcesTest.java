package io.gewu.platform.asset;

import static io.gewu.platform.asset.PublishedSegments.Status.*;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.PRODUCTION_CALENDAR;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.persistence.ResourceMapper.Header;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.json.WireException;
import java.time.*;
import java.util.*;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MeteringResourcesTest {
  static final Identity SPACE = new Identity("plant");
  static final AssetResourceRef REF =
      new AssetResourceRef(SPACE, PRODUCTION_CALENDAR, new Identity("annual"), new Revision("7"));
  static final long START = 1767225600000L;
  static final long END = 1798761600000L;

  static ProductionCalendar annual() {
    var days = new ArrayList<Day>();
    for (int i = 0; i < 365; i++) {
      var date = LocalDate.of(2026, 1, 1).plusDays(i);
      var shifts = new ArrayList<Shift>();
      for (int j = 0; j < 3; j++) {
        var time = date.atTime(8, 0).atZone(ZoneId.of("Asia/Shanghai")).plusHours(j * 8L);
        shifts.add(new Shift(new Identity("shift" + j), "班" + j, Kind.SHIFT,
            time.toInstant().toEpochMilli(), time.plusHours(8).toInstant().toEpochMilli()));
      }
      days.add(new Day(date, false, shifts));
    }
    return new ProductionCalendar(REF, "Asia/Shanghai", LocalTime.of(8, 0), days, List.of());
  }

  static final List<CalendarSegment> PARTS = PublishedSegments.split(annual());
  static final Header HEADER = new Header("全年", START, END,
      PARTS.stream().map(p -> p.contentDigest().value()).collect(Collectors.joining(",")));

  private PublishedSegments.Page next(PublishedSegments.Cursor cursor, IntFunction<CalendarSegment> load) {
    return PublishedSegments.next(REF, HEADER, cursor, END, END, load);
  }

  @Test void canonicalYearAndReplay() {
    var first = next(null, PARTS::get);
    assertFalse(first.last());
    assertEquals(first, next(null, PARTS::get));
    var last = next(first.cursor(), PARTS::get);
    assertTrue(last.last());
    assertEquals(900, first.segment().calendar().periods().size());
    assertEquals(195, last.segment().calendar().periods().size());
    assertEquals(1793145600000L, last.segment().startMillis());
    assertEquals(END, last.segment().endMillis());
    assertEquals("sha256:0e2a9d1ad9df155eae92b414a6999165a11e9a4d3b9a7251c822ccf250333b91",
        first.cursor().digest().value());
    assertEquals("sha256:0f46cd3223b4ca088e1e21886018a5a8b43cab06cb00073b820d14baee6e4138",
        last.cursor().digest().value());
    assertEquals("CALENDAR_EXHAUSTED",
        assertThrows(WireException.class, () -> next(last.cursor(), PARTS::get)).diagnostic().code());
  }

  @Test void exactVersionAndBoundaryRequired() {
    var cursor = next(null, PARTS::get).cursor();
    var other = new AssetResourceRef(SPACE, PRODUCTION_CALENDAR, REF.resourceId(), new Revision("8"));
    for (var invalid : List.of(
        new PublishedSegments.Cursor(other, 0, cursor.endMillis(), cursor.digest()),
        new PublishedSegments.Cursor(REF, 0, cursor.endMillis() - 1, cursor.digest()),
        new PublishedSegments.Cursor(REF, 0, cursor.endMillis(), PARTS.get(1).contentDigest()),
        new PublishedSegments.Cursor(REF, -1, cursor.endMillis(), cursor.digest()))) {
      assertEquals("SEGMENT_CONFLICT",
          assertThrows(WireException.class, () -> next(invalid, PARTS::get)).diagnostic().code());
    }
    assertEquals("SEGMENT_CONFLICT",
        assertThrows(WireException.class, () -> next(cursor, i -> PARTS.get(0))).diagnostic().code());
    assertEquals("SEGMENT_MISSING",
        assertThrows(WireException.class, () -> next(cursor, i -> null)).diagnostic().code());
  }

  @Test void expiryStillAllowsCoveredHistory() {
    assertEquals(NOT_STARTED, PublishedSegments.status(HEADER, START - 1, START));
    assertEquals(AVAILABLE, PublishedSegments.status(HEADER, START, END - 1));
    assertEquals(EXPIRING, PublishedSegments.status(HEADER, END - 1, END));
    assertEquals(EXPIRED, next(null, PARTS::get).status());
    assertThrows(WireException.class, () -> PublishedSegments.status(HEADER, END, START));
  }

  @Test void crossSpaceEvenWithMatchingGrantEntry() {
    var other = new AssetResourceRef(new Identity("other"), PRODUCTION_CALENDAR, REF.resourceId(), REF.version());
    var grant = new MeteringResources.Grant(new AssetManagement.Access(SPACE, true, Long.MAX_VALUE),
        new AssetResourceRef.ReadScope(SPACE, Set.of(other)), Set.of(), Set.of(), Set.of());
    assertEquals("SCOPE_DENIED", assertThrows(SecurityException.class, () -> grant.resource(other)).getMessage());
  }
}
