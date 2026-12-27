package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.power.PowerPlanner.*;
import static io.gewu.examples.power.TestHost.*;
import static org.junit.jupiter.api.Assertions.*;

class PowerIntegralTest {
  @Test void compareEachMillisecondWithIndependentSignedReadingsAcrossFortyWindows() {
    // 逐毫秒寻找当时最近一笔实测，独立校验片段累加、过期、零、负值和中途接管。
    var h = host(CONFIG.replace("IMPORT", "NET").replace("1800000", "37").replace("900000", "13"));
    var samples = new TreeMap<Long, Integer>();
    var random = new Random(20261227);
    for (long at = 0; at < 1480; at += 1 + random.nextInt(25))
      samples.put(at, random.nextInt(5) == 0 ? null : random.nextInt(201) - 100);

    for (var entry : samples.entrySet()) {
      long at = entry.getKey();
      h.advance(at);
      h.send(at, entry.getValue() == null ? null : entry.getValue().toString());
      if (at % 3 == 0) h.recover();
    }
    h.advance(1480);
    assertEquals(40, h.results.size());
    for (int index = 0; index < 40; index++) {
      long area = 0, coverage = 0;
      for (long at = index * 37L; at < (index + 1) * 37L; at++) {
        var latest = samples.floorEntry(at);
        if (latest.getValue() == null || at - latest.getKey() >= 13) continue;
        area += latest.getValue();
        coverage++;
      }
      var result = h.result(index);
      assertEquals(new DecimalValue(BigDecimal.valueOf(area).setScale(6)), result.values().get("area"));
      assertEquals(coverage, integer(result, "coveredMillis"));
      assertEquals(37 - coverage, integer(result, "missingMillis"));
      assertEquals(coverage == 37, result.values().get("full") != NullValue.INSTANCE);
    }
  }

  @Test void originalLifetimeAcrossWindowsAndRestart() {
    var h = host(CONFIG.replace("1800000", "300000").replace("900000", "600000"));
    h.send(240000, "60");
    h.advance(300000);
    h.expect(0, "1", 60000, "NO_BASELINE");
    h.advance(600000);
    h.expect(1, "5", 300000, null);
    h.recover();
    h.send(sample(720000, "60", "s240000", "refresh", false));
    h.advance(840000);
    assertEquals(840000, integer(h.current(), "through"));
    h.recover();
    h.advance(1500000);
    h.expect(2, "4", 240000, "EXPIRED");
    assertTrue(h.frame.states().isEmpty() && h.frame.timers().isEmpty());
    assertEquals(3, h.results.size());
    for (var result : h.results) {
      assertEquals(stamp(240000), result.payload().values().get("sampleTime"));
      assertEquals(stamp(840000), result.payload().values().get("validUntil"));
    }
  }

  @Test void samePowerNewMeasurementRenewsButReplayDoesNot() {
    var h = host(CONFIG);
    h.send(0, "60");
    h.send(0, "60.00");
    assertThrows(IllegalArgumentException.class, () -> h.send(sample(100, "60", "s0", "copy", true)));
    h.advance(900000);
    h.send(900000, "60");
    h.advance(1800000);
    h.expect(0, "30", 1800000, null);
    h.send(900000, "60");
    assertEquals("SEALED_POWER", h.diagnostics.get(0).code());
    h.send(1800000, "0");
    h.advance(3600000);
    h.expect(1, "0", 900000, "EXPIRED");
  }

  @Test void badMeasurementAndConflictTruncateUntilRebuilt() {
    var h = host(CONFIG);
    h.send(0, "60");
    h.send(300000, null);
    h.send(900000, "30");
    h.advance(1800000);
    h.expect(0, "12.5", 1200000, "BAD_SAMPLE");
    h.send(1800000, "60");
    h.send(1800000, "120");
    h.send(1800000, "60");
    h.advance(3600000);
    h.expect(1, "0", 0, "CONFLICT");
    h.send(3600000, "0");
    h.advance(4500000);
    h.send(4500000, "0");
    h.advance(5400000);
    h.expect(2, "0", 1800000, null);
  }

  @Test void signedNetHasSeparateContractAndOneWayRejectsReversePower() {
    for (String direction : List.of("IMPORT", "EXPORT")) {
      var h = host(CONFIG.replace("IMPORT", direction));
      assertThrows(IllegalArgumentException.class, () -> h.send(0, "-1"));
      assertTrue(h.frame.states().isEmpty());
    }
    var h = host(CONFIG.replace("IMPORT", "NET"));
    h.send(0, "20");
    h.advance(900000);
    h.send(900000, "-60");
    h.advance(1800000);
    h.expect(0, "-10", 1800000, null);
    assertEquals("NET", string(h.result(0), "direction"));
    assertEquals("netPowerIntegral", h.results.get(0).recordKind());
    assertFalse(IntervalCoverageContract.matches(h.node.outputContracts().get("out")));
    assertThrows(IllegalArgumentException.class, () -> IntervalCoverageContract.read(
        new EventRecord(id("net"), h.results.get(0), Map.of())));
  }

  @Test void integrateMillisecondsBeforeRoundingAndCheckOverflow() {
    var h = host(CONFIG.replace("1800000", "3").replace("Millis\":0", "Millis\":1"));
    h.send(1, "1");
    h.send(2, "1");
    h.send(3, "1");
    h.advance(4);
    h.expect(0, "0.000001", 3, null);
    assertEquals(stamp(1), h.result(0).values().get("start"));
    assertEquals(new DecimalValue(new BigDecimal("3.000000")), h.result(0).values().get("area"));
    var huge = host(CONFIG.replace("1800000", "86400000").replace("900000", "86400000"));
    huge.send(0, "999999999999999999999999.999999");
    assertThrows(IllegalArgumentException.class, () -> huge.advance(86400000));
    assertTrue(huge.results.isEmpty());
  }

  @Test void failedPublicationCanReplayOnlyTheOriginalCandidate() {
    var h = host(CONFIG);
    h.send(0, "60");
    h.advance(900000);
    h.send(900000, "30");
    var action = h.frame.timers().values().iterator().next().action();
    var clock = new ManagedCallbacks.Observation(2000000, h.watermark, 1800000L);
    var before = new ArrayList<OutputRecord>();
    assertThrows(IllegalStateException.class, () ->
        h.callbacks.onTimer(h.frame, clock, (TimerAwareV2) h.operator, action, (port, record) -> {
          before.add(record);
          throw new IllegalStateException("INJECT_OUTPUT_FAILURE");
        }));
    h.recover();
    h.advance(1800000);
    h.expect(0, "22.5", 1800000, null);
    assertEquals(before, h.results);
    assertSame(h.frame, h.callbacks.onTimer(h.frame, clock, (TimerAwareV2) h.operator, action,
        (port, record) -> fail("已消费代次不得再次发出")));
  }

  @Test void rejectsInvalidSettingsWrongOwnerAndUnorderedCallbacks() {
    for (String json : List.of(CONFIG.replace("IMPORT", "ABS"), CONFIG.replace("900000", "0"),
        CONFIG.replace("1800000", "0"), CONFIG.replace("Millis\":0", "Millis\":1800000"),
        CONFIG.replace("\"direction\":\"IMPORT\",", "")))
      assertThrows(IllegalArgumentException.class, () -> host(json));

    var h = host(CONFIG);
    h.send(500, "20");
    assertThrows(IllegalStateException.class, () -> h.send(499, "60"));
    assertThrows(IllegalStateException.class, () -> h.send(1800000, "45"));
    h.frame = h.empty("P102");
    assertThrows(IllegalArgumentException.class, () -> h.send(500, "60"));
  }
}
