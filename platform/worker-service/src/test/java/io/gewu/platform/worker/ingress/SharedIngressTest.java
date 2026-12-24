package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.Step;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class SharedIngressTest {
  private static final String RAW = "{\"deviceId\":\"D1\",\"timestamp\":100,\"properties\":{\"de\":10}}";
  private static final Routing ROUTING = (space, run, version, stage, key) -> key;
  private static final IngressRun.Access ALLOW = (subscription, owner) -> {};

  private static Identity id(String value) { return new Identity(value); }

  private static Subscription plan(String run, String grant, String parser) {
    var ref = new StreamRef(id("plant"), id("source"), id("temperature"), new Revision("1"), new Revision(parser));
    var field = new PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "C");
    var stream = new DataStreamContract(1, ref, List.of(field));
    var key = new Key(stream, PackageDigest.ofBytes(grant.getBytes(UTF_8)), id("live"));
    var partition = new Partition(id("plant"), id(run), id("v1"), id("source"), id("in"));
    return new Subscription(key, partition, Map.of(0, 10L, 1, 20L), id("compute"),
        Map.of(id("D1"), List.of(id("g1"), id("g2"))));
  }

  private static IngressRun open(Subscription plan, InMemoryJournal log, long epoch, IngressRun.Access access) {
    var permit = new Permit(plan.ingress(), epoch, id("permit-" + epoch));
    return new IngressRun(plan, ROUTING, access, permit, log.open(plan.start(), IngressRun.VERSION, permit));
  }

  private static IngressRun run(String run, String grant, String parser) {
    return open(plan(run, grant, parser), new InMemoryJournal(), 1, ALLOW);
  }

  @Test void shareOnlyWithinGrantParserAndPositionAndRecheckBeforeWrite() {
    var enabled = new AtomicBoolean(true);
    var a = open(plan("a", "x", "1"), new InMemoryJournal(), 1, (s, p) -> {
      if (!enabled.get()) throw new SecurityException();
    });
    var b = run("b", "x", "1");
    var c = run("c", "y", "1");
    var d = run("d", "x", "2");
    var request = a.request(0);
    var groups = SharedIngress.group(List.of(request, b.request(0), c.request(0), d.request(0), a.request(1)));
    assertEquals(4, groups.size());
    assertEquals(2, groups.get(request.cursor()).size());
    var read = new Read(request.cursor(), 10, RAW);
    assertThrows(IllegalArgumentException.class, () -> c.request(0).commit(read, batch -> fail()));
    assertThrows(SecurityException.class, () -> request.commit(read, batch -> enabled.set(false)));
    assertThrows(SecurityException.class, () -> a.request(0));

    assertTrue(b.request(0).commit(read, batch -> assertEquals(2, batch.steps().get(0).downstream().size())));
    enabled.set(true);
    assertEquals(10, a.next().get(0));
    assertEquals(2, SharedIngress.group(List.of(a.request(0), b.request(0))).size());
    assertEquals(11, b.next().get(0));
  }

  @Test void filteredPositionsAndReplaysSurviveInterleavedPartitionsAndRejectGaps() {
    var plan = plan("a", "x", "1");
    var log = new InMemoryJournal();
    var a = open(plan, log, 1, ALLOW);
    var first = a.request(0);
    var read = new Read(first.cursor(), 10, RAW);
    var gap = new Read(new Cursor(plan.key(), 0, 11), 11, RAW);
    assertThrows(IllegalStateException.class, () -> first.commit(gap, batch -> fail()));
    assertThrows(IllegalArgumentException.class, () -> new Read(first.cursor(), 10, "{}"));
    assertThrows(IllegalStateException.class, () -> first.commit(read, batch -> { throw new IllegalStateException(); }));
    assertEquals(plan.starts(), a.next());
    assertTrue(first.commit(read, batch -> {}));

    var other = a.request(1);
    assertTrue(other.commit(new Read(other.cursor(), 20, RAW.replace("D1", "D9")),
        batch -> assertTrue(batch.steps().get(0).downstream().isEmpty())));
    assertTrue(a.request(0).commit(gap, batch -> {}));
    var recovered = open(plan, log, 2, ALLOW);
    assertEquals(Map.of(0, 12L, 1, 21L), recovered.next());
    assertFalse(recovered.request(0).commit(read, batch -> fail()));
    var changed = new Read(first.cursor(), 10, RAW + " ");
    assertThrows(IllegalStateException.class, () -> recovered.request(0).commit(changed, batch -> fail()));
    assertThrows(IllegalStateException.class, () -> open(plan("a", "y", "1"), log, 3, ALLOW));
    assertEquals(11, recovered.input(new Partition(id("plant"), id("a"), id("v1"), id("compute"), id("g2")),
        1).orElseThrow().trigger().offset());
  }

  @Test void fullQueueRetainsTheFrontAndRecoveryChecksTheActualTargetBytes() throws Exception {
    var a = run("a", "x", "1");
    for (int i = 10; i < 12; i++) {
      var request = a.request(0);
      assertTrue(request.commit(new Read(request.cursor(), i, RAW), batch -> {}));
    }

    var target = new Partition(id("plant"), id("a"), id("v1"), id("compute"), id("g1"));
    var version = id("count");
    var start = new Boundary(target, 0, 0, PackageDigest.ofBytes(new byte[0]));
    var permit = new Permit(target, 1, id("holder"));
    var capacity = new Capacity(1, 4096);
    var limits = new Limits(1, 1, 1, 1, capacity, capacity, capacity, Duration.ofSeconds(1), true);
    var release = new CountDownLatch(1);
    var log = new InMemoryJournal();
    try (var journal = log.open(start, version, permit);
         var pool = new PartitionScheduler<Integer>(limits, ROUTING)) {
      var cursor = new IngressTarget(a, permit, journal);
      pool.register(permit, start, version, 0, new Quota(1, 1, 1), (n, event) ->
          new Candidate<>(n + 1, new Step(event.position(), event.kind(), event.trigger(), event.source(),
              List.of(), List.of(), List.of(), List.of())), batch -> {
                try {
                  assertTrue(release.await(10, SECONDS));
                } catch (InterruptedException failure) {
                  throw new AssertionError(failure);
                }
              }, journal);
      try {
        assertEquals(Admission.ACCEPTED, cursor.offer(pool).orElseThrow());
        assertEquals(Admission.FULL, cursor.offer(pool).orElseThrow());
        assertEquals(start, cursor.reconcile());
      } finally {
        release.countDown();
      }
      await().atMost(10, SECONDS).until(() -> pool.status(permit).head().nextPosition() == 1);
      assertEquals(Admission.ACCEPTED, cursor.offer(pool).orElseThrow());
      await().atMost(10, SECONDS).until(() -> pool.status(permit).head().nextPosition() == 2);
      assertEquals(2, cursor.reconcile().nextPosition());
      assertEquals(11, journal.committed(2).steps().get(0).trigger().offset());
      assertTrue(cursor.offer(pool).isEmpty());

      var wrong = run("other", "x", "1");
      assertThrows(IllegalArgumentException.class, () -> new IngressTarget(wrong, permit, journal));
      var conflict = run("a", "x", "1");
      var request = conflict.request(0);
      request.commit(new Read(request.cursor(), 10, RAW + " "), batch -> {});
      assertThrows(IllegalStateException.class, () -> new IngressTarget(conflict, permit, journal));
    }
  }

  @Test void uncertainAttemptStopsOnlyItsOwnRunAndAbsencePermitsOriginalInput() {
    var plan = plan("a", "x", "1");
    var log = new InMemoryJournal();
    var a = open(plan, log, 1, ALLOW);
    var b = run("b", "x", "1");
    var request = a.request(0);
    var read = new Read(request.cursor(), 10, RAW);
    log.before = batch -> { throw new IllegalStateException("before"); };
    var failed = assertThrows(PartitionJournal.Uncertain.class, () -> request.commit(read, batch -> {}));
    assertThrows(IllegalStateException.class, () -> a.request(0));
    assertTrue(b.request(0).commit(read, batch -> {}));

    log.before = batch -> {};
    var owner = new Permit(plan.ingress(), 2, id("next"));
    try (var journal = log.open(plan.start(), IngressRun.VERSION, owner)) {
      assertEquals(Outcome.NOT_COMMITTED, journal.lookup(failed.attempt()).outcome());
      var restored = new IngressRun(plan, ROUTING, ALLOW, owner, journal);
      assertTrue(restored.request(0).commit(read, batch -> {}));
      assertEquals(11, restored.next().get(0));
    }
  }
}
