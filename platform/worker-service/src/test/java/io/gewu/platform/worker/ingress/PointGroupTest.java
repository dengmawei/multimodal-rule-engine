package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointGroupTest {
  private final Identity space = new Identity("plant-a");
  private final Identity group = new Identity("G1");
  private final ReadScope scope = new ReadScope(space, Set.of(group));
  private final ReadScope revoked = new ReadScope(space, Set.of());
  private final Path fixtures = Path.of("../build-verification/src/test/resources");
  private final String json = Files.readString(fixtures.resolve("point-contracts/v1/snapshot-1.json"));
  private final List<String> messages = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
  private final SnapshotRef ref = new SnapshotRef(space, group, new Revision("1"),
      new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
  private final PointRouter session = new PointRouter(List.of(new PointRouter.Selection(json, ref, 15_000)), scope);

  PointGroupTest() throws Exception {}

  private PointGroup.Result send(int row) {
    return session.accept(scope, 1, 200L + row, messages.get(row)).groups().get(0);
  }

  @Test void integerPrefixAndDecimalFallbackPreserveTheWholeGroup() {
    long offset = 0;
    for (var pair : List.of(List.of("2147483647", "2147483647"), List.of("-2147483648", "-2147483648"),
        List.of("10", "0.1"), List.of("0.1", "0.2"), List.of("2147483648", "-2147483647"))) {
      session.accept(scope, 1, offset++, messages.get(0).replace("\"de\":10", "\"de\":" + pair.get(0)));
      var result = session.accept(scope, 1, offset++, messages.get(1).replace("\"de\":40", "\"de\":" + pair.get(1)));
      var expected = new java.math.BigDecimal(pair.get(0)).add(new java.math.BigDecimal(pair.get(1)))
          .divide(java.math.BigDecimal.valueOf(2), java.math.MathContext.DECIMAL128);
      assertEquals(expected.doubleValue(), result.groups().get(0).mean().orElseThrow());
    }
  }

  @Test void deviceIdentityAndSampleIdentityAreIndependentOfTemperature() {
    var first = send(0);
    assertEquals(List.of(new Identity("P102")), first.missing());
    assertTrue(first.mean().isEmpty());
    var next = send(1);
    assertEquals(25.0, next.mean().orElseThrow());
    assertEquals("bp102de", next.reading().binding().businessPointId().value());
    assertEquals(201, next.reading().reading().sampleId().source().position());
    assertEquals("properties.de", next.reading().reading().sampleId().subItem());
    assertEquals(30, send(2).mean().orElseThrow());
    assertEquals(35, send(3).mean().orElseThrow());
    var repeated = session.accept(scope, 1, 203, messages.get(3));
    assertTrue(repeated.duplicate());
    assertTrue(repeated.groups().isEmpty());
    assertEquals(35, send(4).mean().orElseThrow());
  }

  @Test void expiryIsExclusiveAndDenominatorDoesNotShrink() {
    send(0);
    send(1);
    var fresh = send(5);
    assertEquals(36, fresh.mean().orElseThrow());
    assertEquals(List.of("P101", "P102"), fresh.members().stream().map(r -> r.assetId().value()).toList());
    assertEquals(List.of(205L, 201L), fresh.members().stream().map(r -> r.reading().source().position()).toList());
    var expired = send(6);
    assertTrue(expired.mean().isEmpty());
    assertTrue(expired.members().isEmpty());
    assertEquals(List.of(new Identity("P102")), expired.missing());
    assertEquals(37, send(7).mean().orElseThrow());
  }

  @Test void sameOffsetOnAnotherPartitionIsIndependent() {
    send(0);
    var result = session.accept(scope, 2, 200, messages.get(1));
    assertEquals(25, result.groups().get(0).mean().orElseThrow());
  }

  @Test void invalidInputAndAuthorizationLossDoNotAdvanceTheCursor() {
    assertThrows(WireException.class, () -> new PointRouter(
        List.of(new PointRouter.Selection("invalid", ref, 15_000)), revoked));
    send(0);
    assertThrows(SecurityException.class, () -> session.accept(revoked, 1, 201, "invalid"));
    assertThrows(WireException.class, () -> session.accept(scope, 1, 201,
        messages.get(1).replace("42", "\"bad\"")));
    // 路由前按设备筛选，若绕过路由把未绑定设备送入指定机组，仍应拒绝。
    var snapshot = new AssetBindingSnapshotJsonCodec().read(json, ref, scope);
    var unrelated = new DataStreamJsonCodec().parse(snapshot.stream(), 1, 201,
        messages.get(1).replace("D2", "D3"));
    assertThrows(PointContractException.class, () -> new PointGroup(snapshot, 15_000).evaluate(unrelated));
    assertEquals(25, send(1).mean().orElseThrow());
    assertThrows(IllegalStateException.class, () -> session.accept(scope, 1, 201, messages.get(2)));
    assertEquals(30, send(2).mean().orElseThrow());
  }
}
