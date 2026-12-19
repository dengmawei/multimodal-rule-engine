package io.gewu.platform.verification;

import static io.gewu.platform.verification.GroupTemperatureReplay.*;
import static io.gewu.platform.verification.GroupTemperatureToolIT.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.verification.KafkaRunFixture.RawPosition;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GroupTemperatureToolTest {
  @TempDir Path run;

  /** 离线测试只有来源位点是合成的，两个目标仍使用不同 JVM、端口和磁盘目录。 */
  private Map<Integer, RawPosition> synthetic(GroupTemperatureReplay replay) throws IOException {
    var positions = new LinkedHashMap<Integer, RawPosition>();
    var rows = new ArrayList<String>();
    for (int alias : replay.branch.arrivals()) {
      boolean seen = positions.containsKey(alias);
      var p = positions.computeIfAbsent(alias, key ->
          new RawPosition("offline", "sample", "synthetic", 0, positions.size(), 1));
      rows.add(JSON.writeValueAsString(new Arrival(alias, seen ? "REREAD" : "SEND", p)));
    }
    Files.write(run.resolve("positions.jsonl"), rows);
    return replay.positions(run);
  }

  @ParameterizedTest
  @ValueSource(strings = {"normal", "replay", "beforeExpiry", "expiryRefill", "lostSecond", "lostThird", "addB"})
  void independentTargets(String name) throws Exception {
    var replay = new GroupTemperatureReplay(name);
    try (var pair = new Pair(run)) {
      pair.start(replay);
      pair.exercise(replay, synthetic(replay), "TOOL_OFFLINE");
    }
  }

  @Test
  void legacyConstructorStillLosesFirstReceipt() throws Exception {
    var replay = new GroupTemperatureReplay("normal");
    var original = replay.simulated(synthetic(replay)).get(0);
    var owned = new ArrayList<Process>();
    try {
      var legacy = new ReceiptTargetFixture(HTTP, run, run, owned);
      var probe = new ReceiptProbe(HTTP, run, "isolated-sample-target");
      var effect = new Effect(101, "isolated-sample-target", original.id(), original.payload());
      assertEquals(502, probe.put(effect).statusCode());
      assertEquals(1, legacy.appliedEffects());
      assertTrue(Files.exists(probe.store.resolve("first-receipt-lost")));
    } finally {
      for (var process : owned) PreviewApplicationsIT.stop(process);
    }
  }

  @Test
  void restartAndIdempotency() throws Exception {
    var replay = new GroupTemperatureReplay("normal");
    var positions = synthetic(replay);
    var original = replay.simulated(positions).get(0);
    try (var pair = new Pair(run)) {
      pair.start(replay);
      var a = pair.probes.get("A");
      var fixture = pair.fixtures.get("A");
      assertEquals(200, a.put(original).statusCode());
      fixture.stopForFailure();
      fixture.start();
      assertEquals("CONFIRMED", a.lookup(original.id(), original.payload()));
      assertEquals(200, a.put(original).statusCode());
      var afterRetry = check(replay, positions).targets().get(0);
      assertEquals(2, afterRetry.attempts());
      assertEquals(1, afterRetry.applied());
      assertEquals(0, afterRetry.pending());
      assertEquals(409, a.put(new Effect(101, "A", original.id(), "{}")).statusCode());
      assertEquals(original.payload(), fixture.applied(original.id()));
      assertEquals(1, fixture.appliedEffects());
      assertEquals(200, a.put(new Effect(101, "A", "effect-" + hash("new"), original.payload())).statusCode());
      assertEquals(2, fixture.appliedEffects());
      assertEquals(4, fixture.puts().size());
      assertEquals(0, pair.fixtures.get("B").appliedEffects());
    }
  }

  @Test
  void missedFaultAndOfflineEmptyTargetCannotPass() throws Exception {
    var normal = new GroupTemperatureReplay("normal");
    var positions = synthetic(normal);
    try (var pair = new Pair(run)) {
      pair.start(normal);
      pair.exercise(normal, positions, "TOOL_OFFLINE");
      var fault = new GroupTemperatureReplay("lostSecond");
      assertEquals("A FAULT_NOT_HIT", check(fault, positions).firstDifference());
      pair.fixtures.get("B").stopForFailure();
      assertEquals("B UNREACHABLE", check(normal, positions).firstDifference());
    }
  }

  @Test
  void unresolvedCannotPassAndOtherTargetCanStillWrite() throws Exception {
    var replay = new GroupTemperatureReplay("lostThird");
    var positions = synthetic(replay);
    var effects = replay.simulated(positions);
    try (var pair = new Pair(run)) {
      pair.start(replay);
      var a = pair.probes.get("A");
      assertEquals(200, a.put(effects.get(0)).statusCode());
      assertEquals(200, a.put(effects.get(1)).statusCode());
      assertThrows(IOException.class, () -> a.put(effects.get(2)));
      assertEquals("BLOCKED", a.lookup(effects.get(0).id(), effects.get(0).payload()));
      var b = pair.probes.get("B");
      var other = new Effect(103, "B", "effect-" + hash("b"), effects.get(2).payload());
      assertTrue(b.validReceipt(b.put(other), other.id(), other.payload()));
      assertEquals("CONFIRMED", b.lookup(other.id(), other.payload()));
      var report = check(replay, positions);
      assertEquals(1, report.targets().get(0).pending());
      assertEquals("A #3 BLOCKED", report.firstDifference());
    }
  }

  @Test
  void queryingAnotherIdentityDoesNotProveTheFault() throws Exception {
    var replay = new GroupTemperatureReplay("lostThird");
    var positions = synthetic(replay);
    var effects = replay.simulated(positions);
    try (var pair = new Pair(run)) {
      pair.start(replay);
      var a = pair.probes.get("A");
      assertEquals(200, a.put(effects.get(0)).statusCode());
      assertEquals(200, a.put(effects.get(1)).statusCode());
      assertThrows(IOException.class, () -> a.put(effects.get(2)));
      assertEquals("BLOCKED", a.lookup(effects.get(0).id(), effects.get(0).payload()));
      a.resume();
      assertEquals("A LOOKUP_NOT_BLOCKED", check(replay, positions).firstDifference());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"CONTENT", "MISSING", "EXTRA", "IDENTITY_OR_ORDER"})
  void detectsWrongFieldMissingDuplicateOrReordered(String fault) throws Exception {
    var replay = new GroupTemperatureReplay("normal");
    var positions = synthetic(replay);
    var effects = new ArrayList<>(replay.simulated(positions));
    var first = effects.get(0);
    switch (fault) {
      case "CONTENT" -> effects.set(0, new Effect(101, "A", first.id(), first.payload().replace("25", "41.5")));
      case "MISSING" -> effects.remove(2);
      case "EXTRA" -> effects.add(new Effect(101, "A", "effect-" + hash("duplicate"), first.payload()));
      case "IDENTITY_OR_ORDER" -> Collections.swap(effects, 0, 1);
      default -> fail();
    }

    try (var pair = new Pair(run)) {
      pair.start(replay);
      for (var effect : effects) assertEquals(200, pair.probes.get("A").put(effect).statusCode());
      var report = check(replay, positions);
      assertTrue(report.firstDifference().endsWith(fault), report.firstDifference());
      assertEquals(effects.size(), report.targets().get(0).applied());
    }
  }

  private GroupTemperatureReport check(GroupTemperatureReplay replay, Map<Integer, RawPosition> positions)
      throws Exception {
    return GroupTemperatureReport.check(HTTP, run, replay, positions, "TOOL_OFFLINE");
  }
}
