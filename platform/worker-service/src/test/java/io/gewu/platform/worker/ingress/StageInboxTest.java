package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.host.PartitionScheduler.Admission.*;
import static io.gewu.platform.worker.ingress.PartitionExecutionTest.*;
import static io.gewu.platform.worker.ingress.StageInbox.Progress.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.StageInbox.Upstream;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class StageInboxTest {
  static final PartitionRoutes ROUTES = routes(2, List.of("A", "B"));
  static final Partition FIRST = partition("read", 0);
  static final Partition SECOND = partition("read", 1);
  static final Partition TARGET = partition("mean", 0);
  static final Partition INBOX = partition("inbox", 0);
  static final Boundary START = StageInbox.start(ROUTES, TARGET, INBOX);
  static final Boundary BASE = new Boundary(TARGET, 0, 0, START.frameDigest());

  static Boundary start(Partition p) { return new Boundary(p, 0, 0, digest("origin")); }

  static Step step(String key, int position, String... messages) {
    var trigger = new Trigger(id("source"), 0, position, id("input"), id(key));
    var outputs = Arrays.stream(messages).map(value ->
        new StageInput(TARGET.stageId(), TARGET.partitionId(), id(value), encode(value))).toList();
    return new Step(position, Kind.INPUT, trigger, encode(key), List.of(), List.of(), outputs, List.of());
  }

  static PartitionBatch source(Partition p) {
    var steps = p.equals(FIRST) ? List.of(step("A", 0, "A1", "A2"), step("A", 1), step("A", 2, "A3"))
        : List.of(step("B", 0, "B1"), step("B", 1, "B2"));
    var batch = new PartitionBatch(permit(p, 1), start(p), id("origin"), STATE, steps);
    ROUTES.requireRoutes(batch);
    return batch;
  }

  static List<Upstream> sources() {
    return List.of(FIRST, SECOND).stream().map(p -> {
      var owner = permit(p, 1);
      var journal = new InMemoryJournal().open(start(p), STATE, owner);
      assertEquals(Outcome.COMMITTED, journal.submit(source(p)).outcome());
      return new Upstream(owner, journal);
    }).toList();
  }

  static List<String> read(StageInbox inbox) {
    var values = new ArrayList<String>();
    for (int i = 0; inbox.input(TARGET, i).isPresent(); i++) {
      var event = inbox.input(TARGET, i).orElseThrow();
      assertEquals(id("group"), event.trigger().groupId());
      values.add(new String(PartitionUpdate.decode(event.source()), UTF_8));
    }
    return values;
  }

  @Test void lostReceiptFreezesUntilReopenedAndResumesInsideOriginalBatch() {
    for (boolean written : List.of(false, true)) {
      var sources = sources();
      var store = new InMemoryJournal();
      var original = new AtomicReference<PartitionBatch>();
      var first = permit(INBOX, 1);
      try (var journal = store.open(START, StageInbox.VERSION, first)) {
        var inbox = new StageInbox(ROUTES, TARGET, first, journal, sources, () -> {}, Optional.empty());
        assertEquals(RECORDED, inbox.advance(SECOND, original::set));
        if (written) store.after = batch -> { throw new IllegalStateException("lost ack"); };
        else store.before = batch -> { throw new IllegalStateException("not written"); };
        assertThrows(PartitionJournal.Uncertain.class, () -> inbox.advance(FIRST, original::set));
        assertThrows(IllegalStateException.class, () -> inbox.advance(SECOND, original::set));
        assertThrows(IllegalStateException.class, () -> inbox.input(TARGET, 1));
        assertEquals(Outcome.UNKNOWN, journal.lookup(original.get().reference()).outcome());
      }

      store.before = store.after = batch -> {};
      var owner = permit(INBOX, 2);
      try (var journal = store.open(START, StageInbox.VERSION, owner)) {
        var result = journal.lookup(original.get().reference());
        assertEquals(written ? Outcome.COMMITTED : Outcome.NOT_COMMITTED, result.outcome());
        var inbox = new StageInbox(ROUTES, TARGET, owner, journal, sources, () -> {}, Optional.of(original.get()));
        if (!written) assertThrows(IllegalStateException.class, () -> inbox.advance(SECOND, batch -> fail()));
        if (!written) assertEquals(RECORDED, inbox.advance(FIRST,
            batch -> assertEquals(original.get().steps(), batch.steps())));
        assertEquals(RECORDED, inbox.advance(FIRST, batch -> {}));
        assertEquals(RECORDED, inbox.advance(SECOND, batch -> {}));
        assertEquals(RECORDED, inbox.advance(FIRST, batch -> {}));
        assertEquals(EMPTY, inbox.advance(FIRST, batch -> fail()));
        assertEquals(EMPTY, inbox.advance(SECOND, batch -> fail()));
        assertEquals(List.of("B1", "A1", "A2", "B2", "A3"), read(inbox));
        assertEquals(5, journal.head().nextPosition());
      }
    }
  }

  @Test void missingFeedWrongRouteSubstitutedHistoryAndRevocationFailClosed() {
    var sources = sources();
    var store = new InMemoryJournal();
    var owner = permit(INBOX, 1);
    try (var journal = store.open(START, StageInbox.VERSION, owner)) {
      assertThrows(IllegalArgumentException.class, () ->
          new StageInbox(ROUTES, TARGET, owner, journal, sources.subList(0, 1), () -> {}, Optional.empty()));
      var active = new AtomicBoolean(true);
      var inbox = new StageInbox(ROUTES, TARGET, owner, journal, sources, () -> {
        if (!active.get()) throw new SecurityException("revoked");
      }, Optional.empty());
      assertEquals(RECORDED, inbox.advance(FIRST, batch -> {}));
      assertThrows(SecurityException.class, () -> inbox.advance(SECOND, batch -> active.set(false)));
      assertEquals(1, journal.head().nextPosition());
    }
    var source = source(FIRST);
    var old = source.steps().get(0);
    var invalid = new Step(0, Kind.INPUT, old.trigger(), old.source(), List.of(), List.of(),
        List.of(new StageInput(TARGET.stageId(), id("p1"), id("A1"), encode("A1"))), List.of());
    assertThrows(IllegalArgumentException.class, () -> ROUTES.requireRoutes(
        new PartitionBatch(source.writer(), start(FIRST), id("wrong"), STATE, List.of(invalid))));

    var next = permit(INBOX, 2);
    try (var journal = store.open(START, StageInbox.VERSION, next);
         var altered = new InMemoryJournal().open(start(FIRST), STATE, source.writer())) {
      altered.submit(new PartitionBatch(source.writer(), start(FIRST), id("other"), STATE, source.steps()));
      var swapped = List.of(new Upstream(source.writer(), altered), sources.get(1));
      assertThrows(IllegalStateException.class, () ->
          new StageInbox(ROUTES, TARGET, next, journal, swapped, () -> {}, Optional.empty()));
    }
  }

  @Test void sharedPoolValidatesOutgoingRoutesBeforeRetentionAndDeliversAcrossStages() {
    var owner = permit(INBOX, 1);
    var a = permit(FIRST, 1);
    var b = permit(SECOND, 1);
    var dst = permit(TARGET, 1);
    var originals = new AtomicInteger();
    try (var log = new InMemoryJournal().open(START, StageInbox.VERSION, owner);
         var one = new InMemoryJournal().open(start(FIRST), STATE, a);
         var two = new InMemoryJournal().open(start(SECOND), STATE, b);
         var pool = new PartitionScheduler<Map<Identity, Integer>>(LIMITS, ROUTES, RESERVES)) {
      var inputs = List.of(new Upstream(a, one), new Upstream(b, two));
      var inbox = new StageInbox(ROUTES, TARGET, owner, log, inputs, () -> {}, Optional.empty());
      assertEquals(EMPTY, inbox.advance(FIRST, batch -> fail()));
      for (var input : inputs) {
        var permit = input.owner();
        var step = source(permit.partition()).steps().get(0);
        pool.register(permit, input.journal().head(), STATE, Map.of(), QUOTA, (previous, event) -> {
          if (permit.equals(a)) return new Candidate<>(previous, step);
          var wrong = new StageInput(TARGET.stageId(), id("p1"), id("wrong"), event.source());
          return new Candidate<>(previous, new Step(0, Kind.INPUT, event.trigger(), event.source(),
              List.of(), List.of(), List.of(wrong), List.of()));
        }, batch -> originals.incrementAndGet(), input.journal());
        assertEquals(ACCEPTED, pool.offer(permit, new Event(0, step.kind(), step.trigger(), step.source())));
      }
      drained(pool, a);
      await().atMost(5, SECONDS).until(() -> pool.status(b).phase() == Phase.FAILED);
      assertEquals("HANDOFF_ROUTE_CONFLICT", pool.status(b).failure().getMessage());
      assertEquals(1, pool.status(b).items());
      assertEquals(1, originals.get());
      assertEquals(EMPTY, inbox.advance(SECOND, batch -> fail()));
      assertEquals(RECORDED, inbox.advance(FIRST, batch -> {}));
      assertEquals(RECORDED, inbox.advance(FIRST, batch -> {}));
      assertEquals(List.of("A1", "A2"), read(inbox));
      try (var output = new InMemoryJournal().open(BASE, STATE, dst, access(dst, inbox::requireAccepted))) {
        pool.register(dst, BASE, STATE, Map.of(), QUOTA, PartitionExecutionTest::count, batch -> {}, output);
        var cursor = new IngressTarget(inbox, dst, output);
        assertEquals(ACCEPTED, cursor.offer(pool).orElseThrow());
        assertEquals(ACCEPTED, cursor.offer(pool).orElseThrow());
        drained(pool, dst);
        assertEquals(2, cursor.reconcile().nextPosition());
      }
    }
  }

  @Test void queuedCancellationCannotAcknowledgeOrLoseTheTargetTail() throws Exception {
    var owner = permit(INBOX, 1);
    var gate = new CountDownLatch(1);
    var targetStore = new InMemoryJournal();
    var first = permit(TARGET, 1);
    var next = permit(TARGET, 2);
    try (var journal = new InMemoryJournal().open(START, StageInbox.VERSION, owner);
         var pool = new PartitionScheduler<Map<Identity, Integer>>(LIMITS, ROUTES, RESERVES)) {
      var inbox = new StageInbox(ROUTES, TARGET, owner, journal, sources(), () -> {}, Optional.empty());
      for (var p : List.of(FIRST, SECOND, FIRST, SECOND, FIRST))
        assertEquals(RECORDED, inbox.advance(p, batch -> {}));
      targetStore.before = batch -> {
        try { assertTrue(gate.await(10, SECONDS)); }
        catch (InterruptedException failure) { throw new AssertionError(failure); }
      };
      try (var target = targetStore.open(BASE, STATE, first, access(first, inbox::requireAccepted))) {
        var cursor = new IngressTarget(inbox, first, target);
        pool.register(first, BASE, STATE, Map.of(), QUOTA, PartitionExecutionTest::count, b -> {}, target);
        assertEquals(ACCEPTED, cursor.offer(pool).orElseThrow());
        await().atMost(5, SECONDS).until(() -> pool.status(first).phase() == Phase.SUBMITTING);
        for (int i = 1; i < 5; i++) assertEquals(ACCEPTED, cursor.offer(pool).orElseThrow());
        assertEquals(Phase.SUBMITTING, pool.cancel(first));
        gate.countDown();
        await().atMost(5, SECONDS).until(() -> pool.status(first).phase() == Phase.CANCELLED);
        assertEquals(1, cursor.reconcile().nextPosition());
      } finally {
        gate.countDown();
      }

      try (var recovered = targetStore.open(BASE, STATE, next, access(next, inbox::requireAccepted))) {
        var cursor = new IngressTarget(inbox, next, recovered);
        pool.register(next, recovered.head(), STATE, pool.status(first).committed(),
            QUOTA, PartitionExecutionTest::count, b -> {}, recovered);
        assertEquals(FENCED, pool.offer(first, inbox.input(TARGET, 1).orElseThrow()));
        for (int i = 1; i < 5; i++) assertEquals(ACCEPTED, cursor.offer(pool).orElseThrow());
        drained(pool, next);
        assertEquals(5, cursor.reconcile().nextPosition());
        assertEquals(5, pool.status(next).committed().get(id("group")));
        assertTrue(cursor.offer(pool).isEmpty());
        var changed = step("group", 5);
        var invalid = new PartitionBatch(next, recovered.head(), id("bogus"), STATE, List.of(changed));
        assertThrows(IllegalStateException.class, () -> recovered.submit(invalid));
      }
    }
  }
}
