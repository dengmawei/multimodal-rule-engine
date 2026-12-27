package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.window.Replay.*;
import static io.gewu.examples.window.WindowSpec.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowTest {
  @Test void skipsPartialFirstAndNeverRenewsPriorValueAcrossRecovery() {
    var h = new Replay("\"observedFromMillis\":-4000", "P101");
    h.sample("before", -5000, 60, 15000);
    h.advance(9999);
    assertTrue(h.results.isEmpty());
    h.advance(10000);
    h.recover();
    h.advance(30000);
    assertEquals(3, h.results.size());
    for (int i = 0; i < 3; i++) {
      var value = h.results.get(i);
      assertMean(value, i == 0 ? "60" : null);
      assertEquals(0, num(value.payload(), "count"));
      assertEquals(10000 * i, num(value.payload(), "start"));
      assertEquals(10000 - 5000 * i, num(value.payload(), "coveredMillis"));
    }
  }

  @Test void expiryReplacementAtCloseAndDistinctEqualSamples() {
    var h = new Replay("", "P101");
    h.sample("a", 0, 0, 5000);
    h.sample("b", 5000, 20, 10000);
    h.sample("b", 5000, 20, 10000);
    assertThrows(IllegalArgumentException.class, () -> h.sample("b", 5000, 21, 10000));
    h.sample("c", 5000, 20, 10000);
    h.advance(10000);
    h.sample("d", 10000, 40, 20000);
    h.advance(20000);
    assertMean(h.results.get(0), "10");
    assertMean(h.results.get(1), "40");
    assertEquals(3, num(h.results.get(0).payload(), "count"));
    assertEquals(2, list(h.results.get(0).payload(), "segments").size());
    assertThrows(IllegalArgumentException.class, () -> h.sample("expired", 20000, 21, 20000));
  }

  @Test void noBackfillOrResurrectionAndNoRoundingAtThreshold() {
    for (int gap : List.of(0, 1)) {
      var h = new Replay("\"coveragePercent\":50", "P101");
      h.sample("a", 2000 + gap, 60, 30000);
      h.sample("bad", 7000, null, 30000);
      h.advance(20000);
      assertEquals(5000 - gap, num(h.results.get(0).payload(), "denominator"));
      assertMean(h.results.get(0), gap == 0 ? "60" : null);
      assertMean(h.results.get(1), null);
    }
  }

  @Test void coverageAndParticipationAreIndependentAndAbsenceDoesNotClose() {
    for (var option : List.of("", "\"minimumMembers\":1", "\"coveragePercent\":50")) {
      String device = option.contains("Members") ? "" : option;
      var a = new Replay(device, "P101");
      var b = new Replay(device, "P102");
      var group = group(option);
      a.sample("a", 0, 16, 10000);
      b.sample("b", 0, 40, 5000);
      a.advance(20000);
      b.advance(20000);
      group.send(a.results.get(0));
      group.send(a.results.get(1));
      group.advance(99999);
      assertTrue(group.results.isEmpty());
      group.send(b.results.get(1));
      group.recover();
      group.send(b.results.get(0));
      group.send(b.results.get(0));
      group.send(b.results.get(1));
      assertEquals(2, group.results.size());
      assertMean(group.results.get(0), null);
      var first = group.results.get(1);
      assertMean(first, option.isEmpty() ? null : device.isEmpty() ? "16" : "28");
      assertEquals(1, num(first.payload(), "partialCoverage"));
      assertEquals(device.isEmpty() ? 1 : 2, num(first.payload(), "participating"));
      assertEquals(2, num(first.payload(), "expected"));
    }
  }

  private static OutputRecord revise(OutputRecord record, int revision) {
    var fields = new TreeMap<>(record.payload().values());
    fields.put("revision", new Int64Value(revision));
    return new OutputRecord(record.recordKind(), record.entityKey(), record.eventTime(), new ObjectValue(fields),
        record.quality(), new RecordChange.Upsert(((RecordChange.Upsert) record.change()).resultKey(),
            new Revision(Integer.toString(revision))));
  }

  @Test void onlyCommonCutoffsReplaceWithdrawAndAlwaysFinalize() {
    String refresh = "\"refreshMillis\":4000";
    var g = group(refresh);
    var a = new Replay(refresh, "P101");
    var b = new Replay(refresh, "P102");
    var changed = new Replay(refresh, "P101");
    var missing = new Replay(refresh, "P101");
    a.sample("a", 0, 10, 15000);
    b.sample("b", 0, 40, 15000);
    changed.sample("c", 0, 20, 15000);
    missing.sample("d", 0, null, 15000);
    for (var h : List.of(a,b,changed,missing)) h.advance(10000);
    g.send(a.results.get(0));
    g.send(b.results.get(0));
    g.send(a.results.get(1));
    assertEquals(1, g.results.size());
    g.send(b.results.get(1));
    assertThrows(IllegalArgumentException.class, () -> g.send(changed.results.get(1)));
    g.send(revise(changed.results.get(1), 3));
    g.send(revise(missing.results.get(1), 4));
    g.send(a.results.get(1));
    g.recover();
    g.send(revise(a.results.get(1), 5));
    g.send(revise(a.results.get(2), 6));
    g.send(b.results.get(2));
    g.send(revise(changed.results.get(1), 7));
    assertEquals(6, g.results.size());
    assertMean(g.results.get(2), "30");
    assertMean(g.results.get(3), null);
    assertEquals(1, num(g.results.get(3).payload(), "participating"));
    assertMean(g.results.get(4), "25");
    assertMean(g.results.get(5), "25");
    assertEquals("FINAL", str(g.results.get(5).payload(), "stage"));
    assertEquals(1, g.results.stream().map(r -> str(r.payload(), "resultId")).distinct().count());
    for (int i = 0; i < 6; i++) assertEquals(i + 1, num(g.results.get(i).payload(), "revision"));
  }

  @Test void sampleCountAndExtremaKeepZeroAndExcludeCarry() {
    var h = new Replay("""
        "window":{"timeSource":"SAMPLE","alignment":"FIXED","startMillis":"-3","endMillis":"7",
        "metric":"SAMPLES","unit":"bar"},"minimumSamples":2
        """, "P101");
    h.sample("partial", 5, 80, 500);
    h.advance(7);
    assertTrue(h.results.isEmpty());
    h.sample("zero", 7, 0, 7);
    h.sample("negative", 16, -4, 16);
    h.advance(17);
    h.sample("next", 17, 20, 17);
    h.advance(37);
    assertMean(h.results.get(0), "-2");
    assertEquals(0, num(h.results.get(0).payload(), "max"));
    assertEquals(-4, num(h.results.get(0).payload(), "min"));
    assertEquals(1, num(h.results.get(1).payload(), "count"));
    assertMean(h.results.get(1), null);
    assertEquals(0, num(h.results.get(2).payload(), "count"));
    assertMean(h.results.get(2), null);
  }

  @Test void membershipThresholdUsesExactFractionAndFinalWaitsForNoValue() {
    var roster = roster("P101", "P102", "P103");
    for (int threshold : List.of(66, 67)) {
      var c = config("\"memberPercent\":" + threshold, true);
      var planner = new SameWindow();
      var g = new Replay(resolve(c, planner, roster), planner, roster, "U01");
      for (String member : List.of("P101", "P102", "P103")) {
        var h = new Replay("", member);
        h.sample("s", 0, 12, member.equals("P103") ? 1 : 10000);
        h.advance(10000);
        assertTrue(g.results.isEmpty());
        g.send(h.results.get(0));
      }
      assertEquals(2, num(g.results.get(0).payload(), "participating"));
      assertMean(g.results.get(0), threshold == 66 ? "12" : null);
    }
  }

  @Test void staleInputAfterCloseCannotBecomeNextCarryAndStateOverflowCannotDropRows() {
    var h = new Replay("", "P101");
    assertThrows(IllegalArgumentException.class, () -> h.send(reading("P101", "ttl", 0, 10, null)));
    h.sample("first", 0, 8, 20000);
    h.advance(10000);
    h.sample("late", 5000, 40, 30000);
    h.advance(20000);
    assertMean(h.results.get(1), "8");
    var before = h.frame;
    var problem = assertThrows(IllegalStateException.class,
        () -> h.sample("x".repeat(17000), 20000, 9, 30000));
    assertEquals("MANAGED_STATE_BYTES_EXCEEDED", problem.getMessage());
    assertSame(before, h.frame);
    assertThrows(IllegalArgumentException.class, () -> h.send(h.results.get(0)));
  }

  @Test void rejectsIncompatibleContractsScopesAndResources() {
    var planner = new SameWindow();
    var c = config("", true);
    var context = new ResolveContext(id("node"), new Revision("1"), REL, Packages.CAPS,
        new ResolveContext.Binding(DIGEST, "gewu.test.window", DIGEST));
    for (var bad : List.of("\"field\":\"pressure\"", "\"policy\":\"STRICT\"", "\"refreshMillis\":5000"))
      assertThrows(IllegalArgumentException.class, () -> planner.resolve(context, c,
          inputs(WindowPlan.result(read(config(bad, false), false), false))));
    for (var bad : List.of("\"refreshMillis\":10000", "\"policy\":\"LOCAL\"", "\"minimumMembers\":3",
        "\"minimumMembers\":1,\"memberPercent\":60", "\"weight\":\"DURATION\""))
      assertThrows(IllegalArgumentException.class, () -> group(bad));
    assertThrows(IllegalArgumentException.class, () -> resolve(c, planner, Map.of()));
    var node = resolve(c, planner, REL);
    assertThrows(IllegalArgumentException.class, () -> new Replay(node, planner, roster("P101"), "U01"));
    var foreign = new Replay("", "P103");
    foreign.sample("s", 0, 40, 10000);
    foreign.advance(10000);
    assertThrows(IllegalArgumentException.class, () -> group("").send(foreign.results.get(0)));
  }
}
