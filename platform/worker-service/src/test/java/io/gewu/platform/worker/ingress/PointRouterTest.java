package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class PointRouterTest {
  private final Identity space = new Identity("plant-a");
  private final Identity first = new Identity("G1");
  private final Identity second = new Identity("G2");
  private final ReadScope scope = new ReadScope(space, Set.of(first, second));
  private final Path samples = Path.of("../build-verification/src/test/resources");
  private final List<String> data = Files.readAllLines(samples.resolve("group-temperature/v1/readings.jsonl"));
  private final AssetBindingSnapshotJsonCodec codec = new AssetBindingSnapshotJsonCodec();
  private final PointRouter.Selection one;
  private final PointRouter.Selection two;

  PointRouterTest() throws Exception {
    var json = Files.readString(samples.resolve("point-contracts/v1/snapshot-1.json"));
    var ref = new SnapshotRef(space, first, new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var g1 = codec.read(json, ref, scope);
    one = new PointRouter.Selection(json, ref, 15_000);
    var p1 = new Identity("P101");
    var p3 = new Identity("P103");
    var binding = new Binding(new Identity("cp3de"), new Identity("D3"), "properties.de",
        new Identity("bp103de"), new Revision("1"));
    var g2 = codec.freeze(second, new Revision("1"), g1.stream(), g1.template(),
        List.of(p1, p3), Map.of(p1, g1.bindings().get(p1), p3, binding));
    two = new PointRouter.Selection(codec.write(g2), g2.ref(), 15_000);
  }

  @Test void oldPlanIgnoresNewDeviceWithoutLosingTheNextUpdate() {
    var session = new PointRouter(List.of(one), scope);
    session.accept(scope, 1, 0, data.get(0));
    var other = data.get(1).replace("D2", "D3");
    var skipped = session.accept(scope, 1, 1, other);
    assertEquals(1, skipped.source().position());
    assertFalse(skipped.duplicate());
    assertTrue(skipped.groups().isEmpty());
    assertTrue(session.accept(scope, 1, 1, other).duplicate());
    assertThrows(IllegalStateException.class, () -> session.accept(scope, 1, 1, data.get(1)));
    assertEquals(25, session.accept(scope, 1, 2, data.get(1)).groups().get(0).mean().orElseThrow());
  }

  @Test void membershipsOverlapButLatestValuesAndDenominatorsRemainIndependent() {
    var session = new PointRouter(List.of(one, two), scope);
    assertEquals(2, session.accept(scope, 1, 0, data.get(0)).groups().size());
    session.accept(scope, 1, 1, data.get(1));
    var other = data.get(1).replace("D2", "D3").replace("40,", "80,");
    assertEquals(45, session.accept(scope, 1, 2, other).groups().get(0).mean().orElseThrow());
    var revoked = new ReadScope(space, Set.of(first));
    assertThrows(SecurityException.class, () -> session.accept(revoked, 1, 3, "invalid"));
    var values = session.accept(scope, 1, 3, data.get(2)).groups();
    assertEquals(List.of(first, second), values.stream().map(v -> v.reading().snapshotRef().groupId()).toList());
    assertEquals(List.of(30., 50.), values.stream().map(v -> v.mean().orElseThrow()).toList());
    assertThrows(IllegalArgumentException.class, () -> new PointRouter(List.of(one, one), scope));
  }

  @Test void failureInSecondGroupDoesNotAdvanceFirstGroup() {
    var session = new PointRouter(List.of(one, two), scope);
    session.accept(scope, 1, 0, data.get(1));
    session.accept(scope, 1, 1, data.get(3).replace("D1", "D3"));
    // G2 已到第 9 秒，D1 的第 5 秒入站无法同时应用。G1 必须仍在等待 P101。
    assertThrows(IllegalStateException.class, () -> session.accept(scope, 1, 2, data.get(2)));
    var result = session.accept(scope, 1, 2, data.get(1)).groups().get(0);
    assertEquals(List.of(new Identity("P101")), result.missing());
    assertTrue(result.mean().isEmpty());
  }

  @Test void concurrentFailureDiscardsBothCandidatesAndTheirSequenceNumbers() throws Exception {
    var pool = Executors.newFixedThreadPool(2);
    var gate = new CyclicBarrier(2);
    var overlap = new AtomicBoolean();
    var observed = new CountDownLatch(2);
    Executor concurrent = task -> pool.execute(() -> {
      try {
        if (overlap.get()) {
          gate.await(5, TimeUnit.SECONDS);
          observed.countDown();
        }
      } catch (Exception failure) {
        // 仍需让任务结束以便报告未达到并发条件。
      } finally {
        task.run();
      }
    });
    try {
      var session = new PointRouter(List.of(one, two), scope, concurrent);
      session.accept(scope, 2, 0, data.get(3).replace("D1", "D3"));
      var rows = List.of(session.parse(1, 0, data.get(1)), session.parse(0, 0, data.get(2)));
      overlap.set(true);
      var error = assertThrows(IllegalStateException.class, () -> session.route(scope, rows));
      assertEquals("EVENT_TIME_REGRESSION", error.getMessage());
      assertEquals(0, observed.getCount());
      overlap.set(false);

      var values = session.accept(scope, 0, 0, data.get(4)).groups();
      assertEquals(List.of(1L, 2L), values.stream().map(PointGroup.Result::sequence).toList());
      assertEquals(List.of(new Identity("P102")), values.get(0).missing());
      assertEquals(30, values.get(1).mean().orElseThrow());
    } finally {
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test void earlierGroupDoesNotChangeTheFanOutOrderOfASharedReading() {
    var session = new PointRouter(List.of(one, two), scope);
    var values = session.route(scope, List.of(
        session.parse(2, 0, data.get(1).replace("D2", "D3")),
        session.parse(0, 0, data.get(0)),
        session.parse(1, 0, data.get(1)),
        session.parse(0, 1, data.get(2))));
    assertEquals(List.of(first, second), values.get(1).groups().stream()
        .map(r -> r.reading().snapshotRef().groupId()).toList());
    assertEquals(List.of(3L, 3L), values.get(3).groups().stream().map(PointGroup.Result::sequence).toList());
    assertTrue(session.accept(scope, 0, 0, data.get(0)).duplicate());
    assertEquals(4, session.accept(scope, 0, 2, data.get(2)).groups().get(0).sequence());
  }
}
