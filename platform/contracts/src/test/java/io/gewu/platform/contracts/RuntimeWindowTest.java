package io.gewu.platform.contracts;

import static io.gewu.platform.contracts.RuntimeWindow.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.DataStreamContract.RecordPosition;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.IntervalCoverageContract.*;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RuntimeWindowTest {
  private final Identity id = new Identity("test");
  private final Revision rev = new Revision("1");

  private Reading reading(long time, long seq) {
    var ref = new StreamRef(id, id, id, rev, rev);
    var report = new SamplingEvent.Report(new RecordPosition(ref, 0, seq), id, time,
        Set.of(id), PackageDigest.ofBytes(new byte[0]));
    return new Reading(2, id, report, TimeSource.SAMPLE, time + 1, time + 3, seq, 0, 0, 15000);
  }

  @Test void halfOpenWindowsAndValidityUseSampleTimeEvenWhenTakeoverIsLate() {
    var first = new RuntimeWindow(2, id, 0, 10000, Policy.TIMELY, ProgressSource.NONE, null, null);
    var next = new RuntimeWindow(2, id, 10000, 20000, Policy.TIMELY, ProgressSource.NONE, null, null);
    var edge = reading(10000, 1);
    assertTrue(first.accepts(reading(0, 1)));
    assertTrue(first.accepts(reading(9999, 1)));
    assertFalse(first.accepts(edge));
    assertTrue(next.accepts(edge));
    assertFalse(edge.validAt(9999));
    assertTrue(edge.validAt(10000));
    assertTrue(edge.validAt(24999));
    assertFalse(edge.validAt(25000));
    assertThrows(IllegalArgumentException.class, () -> new Reading(2, id, edge.report(),
        TimeSource.FIRST_RECEIPT, 10001, 10002, 1, 0, 0, 100));
    assertThrows(IllegalArgumentException.class, () -> new Reading(2, id, edge.report(),
        TimeSource.SAMPLE, 10001, 10002, 1, 0, 0, Long.MAX_VALUE));
  }

  @Test void strictProgressClosesOnlyEarlierInputsAndDoesNotCreateMeterCoverage() {
    assertThrows(IllegalArgumentException.class, () ->
        new RuntimeWindow(2, id, 0, 10000, Policy.STRICT, ProgressSource.NONE, null, null));
    var partial = new Marker(3, 12000, null, 5000L);
    var window = new RuntimeWindow(2, id, 0, 10000, Policy.STRICT, ProgressSource.VERIFIED_MARKER, partial, null);
    assertFalse(window.inputClosed());
    assertTrue(window.accepts(reading(4999, 2)));
    assertFalse(window.accepts(reading(4999, 4)));
    assertTrue(window.accepts(reading(5000, 4)));
    assertThrows(IllegalArgumentException.class, () ->
        new RuntimeWindow(2, id, 0, 10000, Policy.STRICT, ProgressSource.VERIFIED_MARKER, partial, 12000L));

    var end = new Marker(5, 13000, null, 10000L);
    var closed = new RuntimeWindow(2, id, 0, 10000, Policy.STRICT, ProgressSource.VERIFIED_MARKER, end, 13000L);
    window.requireSuccessor(closed);
    assertThrows(IllegalArgumentException.class, () -> closed.requireSuccessor(window));
    assertThrows(IllegalArgumentException.class, () -> window.requireSuccessor(new RuntimeWindow(
        2, id, 0, 10000, Policy.STRICT, ProgressSource.VERIFIED_MARKER, new Marker(4, 12500, null, 4999L), null)));
    assertTrue(new RuntimeWindow(2, id, 0, 10000, Policy.STRICT,
        ProgressSource.BOUNDED_DISORDER, end, null).inputClosed());
    assertFalse(end.sealsInstant(10000));
    assertTrue(end.sealsInstant(9999));
    var right = new TimestampValue(10, 0);
    var prefix = new Prefix(new TimestampValue(0, 0), right);
    var unsupported = new CoverageBoundary(new Address(id, id), right, right);
    assertThrows(IllegalArgumentException.class, () -> prefix.accept(unsupported));
  }

  @Test void clockAndEventActionsAreIndependentAndStaleRegistrationsCannotFire() {
    var key = new RuntimeCommit.BusinessKey(id, id);
    var event = new RuntimeCommit.Action(id, key, id, Domain.EVENT_TIME, 60, 2);
    var clock = new RuntimeCommit.Action(id, key, id, Domain.RUNTIME_CLOCK, 60, 2);
    assertFalse(event.due(2, null, 90));
    assertFalse(event.due(2, 59L, 90));
    assertTrue(event.due(2, 60L, 0));
    assertFalse(clock.due(2, 90L, 59));
    assertTrue(clock.due(2, null, 60));
    assertFalse(clock.due(3, 90L, 90));
    assertFalse(event.due(3, 90L, 90));
  }

  @Test void orderInterleavesTimeJumpsAndBreaksTiesWithoutComparingSourceOffsets() {
    var expected = List.of(
        new Order(50, Phase.UPDATE, 0, 9, 0),
        new Order(60, Phase.CLOSE_INTERVAL, 0, 8, 0),
        new Order(60, Phase.EXPIRE, 0, 7, 0),
        new Order(60, Phase.UPDATE, 0, 6, 0),
        new Order(60, Phase.UPDATE, 1, 4, 0),
        new Order(60, Phase.UPDATE, 1, 5, 0),
        new Order(60, Phase.UPDATE, 1, 5, 1),
        new Order(60, Phase.SNAPSHOT, 0, 1, 0));
    var reversed = new java.util.ArrayList<>(expected);
    java.util.Collections.reverse(reversed);
    assertEquals(expected, reversed.stream().sorted().toList());
  }
}
