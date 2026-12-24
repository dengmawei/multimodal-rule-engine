package io.gewu.platform.asset;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.PointActivity.*;
import io.gewu.platform.asset.PointProduction.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointActivityTest {
  private static final String TIME = "2026-12-23T08:00:00Z";
  private static final Key IN = new Key("P1", "inlet");
  private static final Key OUT = new Key("P1", "dp");
  private static final Key OTHER = new Key("P2", "dp");

  private Edge edge(Key from, Key to, Kind kind) {
    return new Edge(from, to, kind, "pressure", "rule", "3", "point", "delta", "1", "CANDIDATE");
  }

  @Test void onlyActualConnectedPointsCloseTheLoop() {
    var trigger = edge(IN, OUT, Kind.TRIGGER);
    var next = edge(OUT, OTHER, Kind.MEMBER);
    var independent = edge(new Key("P2", "inlet"), IN, Kind.VALUE);
    assertTrue(PointProduction.cycle(List.of(trigger, next, independent, edge(IN, OTHER, Kind.STATE))).isEmpty());
    var back = edge(OTHER, IN, Kind.VALIDITY);
    assertEquals(List.of(trigger, next, back), PointProduction.cycle(List.of(trigger, next, independent, back)));
    var self = edge(IN, IN, Kind.REQUIRED);
    assertEquals(List.of(self), PointProduction.cycle(List.of(self)));
  }

  private Event sample(int pos) { return new Event(pos, "event" + pos, TIME, "0.75", null, null); }

  @Test void gapsStopOnlyAffectedReadersAndRepeatedExpiryCountsOnce() {
    var cursors = List.of(new Cursor("live", Mode.RESIDENT, 0, 5, 0, 0),
        new Cursor("first", Mode.FIRST, 4, 5, 0, 0),
        new Cursor("recover", Mode.RESTORED, 0, 5, 2, 5));
    var gap = new Window("1", 1, 1, TIME, List.of(sample(1), sample(2), sample(4), sample(5)), cursors);
    var readers = gap.view().subscriptions();
    assertEquals(List.of("GAP", "CURRENT", "GAP"), readers.stream().map(Subscription::state).toList());
    assertEquals("2", readers.get(2).verifiedThrough());
    assertEquals(0, readers.get(2).recovered());
    var lost = new Window("1", 1, 2, TIME, List.of(sample(4), sample(5)), cursors);
    assertEquals("RETENTION", lost.view().subscriptions().get(0).state());
    var complete = new Window("1", 2, 1, TIME, List.of(sample(1), sample(2), sample(3), sample(4), sample(5)), cursors);
    assertTrue(complete.advances(gap));
    assertFalse(complete.advances(complete));
    assertThrows(IllegalArgumentException.class, () -> lost.advances(complete));
    assertEquals(List.of(5, 1, 5), complete.view().subscriptions().stream().map(Subscription::count).toList());
    assertEquals(3, complete.view().subscriptions().get(2).recovered());
    var expired = new Window("1", 2, 2, TIME, List.of(sample(1),
        new Event(2, "expire1", TIME, null, "EXPIRED", IN),
        new Event(3, "expire2", TIME, null, "EXPIRED", IN), sample(4)),
        List.of(new Cursor("live", Mode.RESIDENT, 0, 4, 0, 0)));
    assertEquals(1, expired.view().subscriptions().get(0).invalidations());
    assertEquals(2, expired.view().subscriptions().get(0).count());
    assertThrows(IllegalArgumentException.class, () -> expired.advances(complete));
  }
}
