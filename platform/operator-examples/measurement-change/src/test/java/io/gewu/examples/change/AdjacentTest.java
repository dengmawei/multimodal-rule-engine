package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.examples.change.TestHost.*;
import static org.junit.jupiter.api.Assertions.*;

class AdjacentTest {
  @Test void actualSamplesUseOriginalMillisecondsAndSignedRates() {
    var h = instant();
    h.send(0, "60");
    h.send(30_000, "63");
    h.send(120_000, "66");
    h.send(180_000, "65");
    h.send(190_000, "65");
    h.advance(190_000);
    assertEquals(4, h.results.size());
    h.advance(190_001);
    assertEquals("BASELINE", string(h.results.get(0).payload(), "reason"));
    for (int i = 1; i <= 4; i++) {
      var data = h.results.get(i).payload().values();
      assertEquals(new Int64Value(List.of(30_000L, 90_000L, 60_000L, 10_000L).get(i - 1)), data.get("elapsedMillis"));
      assertEquals(decimal(BigDecimal.valueOf(List.of(3, 3, -1, 0).get(i - 1))), data.get("delta"));
      assertEquals(decimal(BigDecimal.valueOf(List.of(6, 2, -1, 0).get(i - 1))), data.get("rate"));
    }
    assertEquals("K/min", h.node.outputContracts().get("out").fields().get("rate").unit());
  }

  @Test void otherFieldAndHeldValuesDoNotMoveBaselineAndGapRebuilds() {
    var h = instant();
    h.send(0, "0");
    var event = h.sample(5, "500", null, null, null, null).event();
    for (String field : List.of("pressure", "temperature")) {
      var values = new HashMap<>(event.payload().values());
      values.put("field", text(field));
      values.put("measured", new BooleanValue(field.equals("pressure")));
      h.send(new InputEvent("in", new EventRecord(id(field),
          output("instantReading", text("P101"), 5, values, "GOOD"), Map.of())));
    }
    h.send(1500, "3");
    h.send(121501, "4");
    h.send(122501, "5");
    h.advance(122502);
    assertEquals(4, h.results.size());
    assertEquals(decimal(new BigDecimal("120")), h.results.get(1).payload().values().get("rate"));
    assertEquals("GAP_EXCEEDED", string(h.results.get(2).payload(), "reason"));
    assertEquals(decimal(BigDecimal.ONE), h.results.get(3).payload().values().get("delta"));
  }

  @Test void onlyExplicitPairCanProveWrapAndMultiplierIsAppliedAfterModulus() {
    var resources = scope("RULE", "2.5");
    var h = new TestHost(resolve(true, PAIR.replace("SOURCE\"", "RULE\""), resources),
        new MeterDelta.Factory(), resources, "M01");
    h.send(h.sample(0, "998", "old", null, null, null));
    h.send(h.sample(1, "5", "old", "s0", 1L, null));
    h.send(h.sample(2, "6", "old", "s1", 0L, null));
    h.send(h.sample(3, "8", "old", "s2", 2L, null));
    h.send(h.sample(4, "9", "old", "s0", 0L, null));
    h.send(h.sample(5, "10", "old", "s4", null, null));
    h.send(h.sample(6, "1000", "old", "s5", 0L, null));
    h.advance(7);
    h.assertAmounts("17.5", "2.5", "UNSUPPORTED_ROLLOVERS", "UNPROVEN_CONTINUITY",
        "UNPROVEN_CONTINUITY", "OUT_OF_RANGE");
  }

  @Test void replacementRetainsUnknownOrUsesOldTerminalAndResumesFromNewBase() {
    for (String terminal : new String[]{null, "999"}) {
      var h = meter(PAIR);
      h.send(h.sample(0, "998", "old", null, null, null));
      h.send(h.sample(1, "2", "new", "s0", 0L, terminal));
      h.send(h.sample(2, "5", "new", "s1", 0L, null));
      h.advance(3);
      h.assertAmounts(terminal == null ? "MISSING_TERMINAL" : "1", "3");
    }
    var h = meter(METER);
    h.send(h.sample(0, "1000", "old", null, null, null));
    h.send(h.sample(300000, "1005", "old", null, null, null));
    h.send(h.sample(900000, "2", "new", null, null, null));
    h.send(h.sample(1800000, "9.5", "new", null, null, null));
    h.advance(1800001);
    h.assertAmounts("5", "MISSING_TERMINAL", "7.5");
  }

  @Test void noInventedZeroOrReboundAndRebaseAfterBadSampleOrExcessGap() {
    var h = meter(METER.replace("86400000", "10"));
    h.send(0, "1000");
    h.advance(1);
    h.assertAmounts();
    h.send(2, "10");
    h.send(3, "1001");
    h.send(4, "1001");
    h.send(15, "1010");
    h.send(16, "1011");
    h.send(17, null);
    h.send(18, "2000");
    h.send(19, "2001");
    h.advance(500);
    h.assertAmounts("SUSPECT_DROP", "REBUILD", "0", "GAP_EXCEEDED", "1", "BAD_SAMPLE", "REBUILD", "1");
  }

  @Test void reorderConflictReplayAndReopenRetainOnlyOneExplainedPrefix() {
    var h = meter(METER);
    h.send(0, "0");
    h.send(20, "20");
    h.advance(10);
    h.send(10, "10");
    h.send(10, "11");
    h.send(10, "10");
    h.send(30, "21");
    h.send(40, "22");
    h.recover();
    h.advance(41);
    h.send(5, "5");
    h.send(40, "22");
    h.advance(42);
    h.assertAmounts("CONFLICT", "REBUILD", "1", "1");
    assertEquals(2, h.diagnostics.size());
  }

  @Test void failedCallbackLeavesOriginalTimerForRetryWithoutChangingIdentity() {
    var h = meter(METER);
    h.send(0, "1");
    h.send(1, "2");
    h.advance(1);
    var action = h.frame.timers().values().iterator().next().action();
    var emitted = new ArrayList<OutputRecord>();
    var clock = new ManagedCallbacks.Observation(0, 1L, 2L);
    assertThrows(IllegalStateException.class, () -> h.callbacks.onTimer(h.frame, clock,
        (TimerAwareV2) h.operator, action, (port, record) -> {
          emitted.add(record);
          if (emitted.size() == 2) throw new IllegalStateException("OUTPUT_FAILED");
        }));
    h.recover();
    h.advance(2);
    assertEquals(emitted, h.results);
    assertSame(h.frame, h.callbacks.onTimer(h.frame, clock, (TimerAwareV2) h.operator, action,
        (port, record) -> fail("stale timer")));
    h.assertAmounts("1");
  }

  @Test void isolatedKeysAndBoundedPendingState() {
    var h = meter(METER);
    h.send(0, "1");
    var first = h.frame;
    h.frame = h.empty("M01");
    assertThrows(IllegalArgumentException.class, () -> h.send(1, "2"));
    h.device = "M01";
    for (int i = 0; i < 32; i++) h.send(i, Integer.toString(300 + i));
    assertThrows(IllegalStateException.class, () -> h.send(32, "332"));
    h.frame = first;
    h.device = "P101";
    h.send(1, "3");
    h.advance(2);
    h.assertAmounts("2");
  }

  @Test void movedIdentityIsRejectedAndHeldRefreshCannotCreateAnotherInterval() {
    var h = meter(METER);
    var first = h.sample(0, "10", null, null, null, null).event();
    var moved = new InputEvent("in", new EventRecord(id("resend"),
        output("counterReading", text("P101"), 1, first.payload().values(), "GOOD"), Map.of()));
    h.send(new InputEvent("in", first));
    assertThrows(IllegalArgumentException.class, () -> h.send(moved));
    h.advance(1);
    assertThrows(IllegalArgumentException.class, () -> h.send(moved));
    h.advance(2);
    h.assertAmounts();
  }

  @Test void missingReadingCanBeBridgedOnlyInsideConfiguredGap() {
    for (String max : List.of("900000", "1800000")) {
      var h = meter(METER.replace("86400000", max));
      h.send(0, "1000");
      h.send(300000, "1005");
      h.send(1800000, "1027.5");
      h.advance(1800000);
      h.assertAmounts("5");
      h.advance(1800001);
      h.assertAmounts("5", max.equals("900000") ? "GAP_EXCEEDED" : "22.5");
    }
  }

  @Test void refusesSnapshotsEvenWithIncreasingValuesAndRejectsUnsafePrecision() {
    for (var h : List.of(instant(), meter(METER))) {
      int revision = 0;
      for (String value : List.of("5", "20", "27.5", "27.5")) {
        var event = h.sample(++revision, value, null, null, null, null).event();
        var snapshot = new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(), event.payload(),
            event.quality(), new RecordChange.Upsert(id("hour"), new Revision(Integer.toString(revision))));
        assertThrows(IllegalArgumentException.class, () -> h.send(new InputEvent("in",
            new EventRecord(event.eventId(), snapshot, Map.of()))));
      }
      assertTrue(h.frame.states().isEmpty());
      assertTrue(h.results.isEmpty());
    }
    var resources = scope("RULE", "0.1");
    var h = new TestHost(resolve(true, METER.replace("SOURCE", "RULE"), resources),
        new MeterDelta.Factory(), resources, "M01");
    h.send(0, "0");
    h.send(1, "0.000001");
    assertThrows(ArithmeticException.class, () -> h.advance(2));
    assertTrue(h.results.isEmpty());
  }
}
