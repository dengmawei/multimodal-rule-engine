package io.gewu.platform.asset;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.PointActivity.*;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.contracts.PointEvent;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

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

  @Test void confirmedSubscriptionsFromIndependentJournals() throws Exception {
    var json = JsonMapper.builder().build();
    var dir = Path.of("../docs/point-subscriptions");
    var evidence = json.readTree(Files.readAllBytes(dir.resolve("point-subscriptions.json")));
    var events = List.of(json.treeToValue(evidence.get("events"), PointEvent[].class));
    var cursors = List.of(json.treeToValue(evidence.get("cursors"), Cursor[].class));
    var point = events.get(0).point();
    var window = PointActivity.committed(point, 2, 3, Instant.parse("2026-12-22T02:00:11Z"),
        5, events, cursors);
    var view = window.view();
    assertEquals("P101.dp", point.businessPointId().value());
    assertEquals(List.of(5, 1, 5), view.subscriptions().stream().map(Subscription::count).toList());
    assertEquals(3, view.subscriptions().get(2).recovered());
    assertEquals("0.85", view.value());
    var bytes = json.writerWithDefaultPrettyPrinter().writeValueAsString(view) + "\n";
    Files.writeString(Path.of("target/subscription-view.json"), bytes);
    assertEquals(json.readTree(Files.readAllBytes(dir.resolve("subscription-view.json"))), json.readTree(bytes));
  }

  @Test void committedWorkerSequenceFeedsSubscriptionAndDiagnosticViews() throws Exception {
    var json = JsonMapper.builder().build();
    var bytes = Files.readAllBytes(Path.of("../docs/point-stream/point-sequence.json"));
    var events = List.of(json.readValue(bytes, PointEvent[].class));
    var point = events.get(0).point();
    var views = new ArrayList<View>();
    for (int head : List.of(5, 6, 7, 8)) {
      var cursors = List.of(new Cursor("resident", Mode.RESIDENT, 0, head, 0, 0),
          new Cursor("first", Mode.FIRST, 4, head, 0, 0),
          new Cursor("restored", Mode.RESTORED, 0, head, 2, 4));
      var at = Instant.parse(events.get(head - 1).effectiveAt());
      var window = PointActivity.committed(point, 2, head, at, head, events.subList(0, head), cursors);
      views.add(window.view());
    }
    assertEquals("EXPIRED", views.get(0).invalidReason());
    assertEquals(Instant.ofEpochSecond(10).toString(), views.get(0).sampleTime());
    assertEquals(List.of(5, 1, 5), views.get(1).subscriptions().stream().map(Subscription::count).toList());
    assertEquals(2, views.get(1).subscriptions().get(2).recovered());
    assertEquals("SENSOR_OFFLINE", views.get(2).invalidReason());
    assertEquals(new Key("P101", "de"), views.get(2).cause());
    assertNull(views.get(2).value());
    assertEquals("37", views.get(3).value());
    assertEquals(2, views.get(3).subscriptions().get(0).invalidations());
    assertThrows(IllegalArgumentException.class, () -> PointActivity.committed(point, 2, 9,
        Instant.ofEpochSecond(103), 8, List.of(events.get(5), events.get(7)), List.of()));
    assertThrows(IllegalArgumentException.class, () -> PointActivity.committed(point, 2, 9,
        Instant.ofEpochSecond(25), 4, events.subList(0, 4), List.of()));
    Files.writeString(Path.of("target/point-views.json"), json.writeValueAsString(views));
  }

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
