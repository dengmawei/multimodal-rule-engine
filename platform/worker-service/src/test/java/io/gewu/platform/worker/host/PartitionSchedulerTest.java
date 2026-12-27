package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.PartitionScheduler.Admission.*;
import static io.gewu.platform.worker.host.PartitionScheduler.Phase.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PartitionSchedulerTest {
  private static final Identity VERSION = id("count-v1");
  private static final Capacity LARGE = new Capacity(500, 500_000);
  private static final Quota QUOTA = new Quota(8, 8, 1);
  private static final Permit A = permit("a", "r", "hot");
  private static final Permit B = permit("a", "r", "cold");
  private static final Permit C = permit("b", "s", "other");

  private static Identity id(String value) { return new Identity(value); }

  private static Permit permit(String space, String run, String key) {
    return new Permit(new Partition(id(space), id(run), id("v1"), id("stage"), id(key)), 1, id("owner"));
  }

  private static Boundary start(Permit permit) {
    return new Boundary(permit.partition(), 0, 0, PackageDigest.ofBytes(new byte[0]));
  }

  private static Event event(Permit permit, long n) {
    var key = permit.partition().partitionId();
    var trigger = new Trigger(id("source"), 0, n, id("sample"), key);
    return new Event(n, Kind.INPUT, trigger, PartitionUpdate.encode(key.value().getBytes(UTF_8)));
  }

  private static Candidate<Integer> count(Integer previous, Event event) {
    int next = previous + 1;
    String value = PartitionUpdate.encode(Integer.toString(next).getBytes(UTF_8));
    var change = new Change(Store.STATE, id("sum"), event.trigger().groupId(), id("count"), value);
    var step = new Step(event.position(), event.kind(), event.trigger(), event.source(),
        List.of(change), List.of(new PointUpdate(id("count"), VERSION, value)), List.of(), List.of());
    return new Candidate<>(next, step);
  }

  private static PartitionScheduler<Integer> scheduler(Limits limits) {
    return new PartitionScheduler<>(limits, (space, run, version, stage, key) -> key);
  }

  private static PartitionScheduler<Integer> scheduler(int threads, int io, int queue, int batch) {
    return scheduler(new Limits(threads, io, queue, 16, LARGE, LARGE,
        new Capacity(batch, LARGE.bytes()), Duration.ofSeconds(5), true));
  }

  private static PartitionJournal register(PartitionScheduler<Integer> pool, Permit permit, Quota quota,
                                           Processor<Integer> processor, Consumer<PartitionBatch> retain,
                                           InMemoryJournal log) {
    var journal = log.open(start(permit), VERSION, permit);
    pool.register(permit, start(permit), VERSION, 0, quota, processor, retain, journal);
    return journal;
  }

  private static PartitionJournal register(PartitionScheduler<Integer> pool, Permit permit) {
    return register(pool, permit, QUOTA, PartitionSchedulerTest::count, batch -> {}, new InMemoryJournal());
  }

  private static void waitFor(CountDownLatch latch) {
    try {
      assertTrue(latch.await(15, SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }

  private static void phase(PartitionScheduler<Integer> pool, Permit permit, Phase expected) {
    await().pollInterval(Duration.ofMillis(5)).atMost(15, SECONDS).untilAsserted(() -> {
      var status = pool.status(permit);
      assertEquals(expected, status.phase(), status::toString);
    });
  }

  @Test void blockedJournalDoesNotOccupyComputeOrExposeCandidateAndCancelWaitsForDecision() {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var log = new InMemoryJournal();
    var thread = new AtomicReference<String>();
    log.before = batch -> {
      thread.set(Thread.currentThread().getName());
      entered.countDown();
      waitFor(release);
    };
    try (var pool = scheduler(1, 2, 0, 8)) {
      register(pool, A, QUOTA, (state, event) -> {
        assertTrue(Thread.currentThread().getName().startsWith("worker-compute-"));
        return count(state, event);
      }, batch -> {}, log);
      register(pool, B);
      assertEquals(ACCEPTED, pool.offer(A, event(A, 0)));
      waitFor(entered);
      assertTrue(thread.get().startsWith("worker-commit-"));
      assertEquals(ACCEPTED, pool.offer(A, event(A, 1)));
      assertEquals(ACCEPTED, pool.offer(B, event(B, 0)));
      phase(pool, B, IDLE);
      assertEquals(1, pool.status(B).committed());
      assertEquals(0, pool.status(A).committed());
      assertEquals(SUBMITTING, pool.cancel(A));
      assertEquals(STOPPED, pool.offer(A, event(A, 2)));
      assertEquals(2, pool.status(A).items());
      release.countDown();
      phase(pool, A, CANCELLED);
      assertEquals(1, pool.status(A).committed());
      assertEquals(1, pool.status(A).head().nextPosition());
      assertEquals(0, pool.status(A).bytes());
    } finally {
      release.countDown();
    }
  }

  @Test void reservedCapacityBoundsQueuesAndCancellationStopsBeforeSubmit() throws Exception {
    int bytes = event(A, 0).bytes();
    var limits = new Limits(2, 1, 0, 3, new Capacity(3, 10_000),
        new Capacity(4, 2L * bytes), new Capacity(3, bytes + 10), Duration.ofSeconds(1), true);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = scheduler(limits);
    try (pool) {
      var journal = register(pool, A, QUOTA, PartitionSchedulerTest::count, batch -> {
        entered.countDown();
        waitFor(release);
      }, new InMemoryJournal());
      register(pool, B);
      register(pool, C);
      var old = new Permit(A.partition(), 2, id("another"));
      assertEquals(FENCED, pool.offer(old, event(A, 0)));
      assertThrows(IllegalStateException.class, () -> pool.cancel(old));
      assertEquals(MISROUTED, pool.offer(A, event(B, 0)));
      assertEquals(GAP, pool.offer(A, event(A, 1)));
      assertEquals(TOO_LARGE, pool.offer(A, new Event(0, Kind.INPUT, event(A, 0).trigger(), "a".repeat(200))));
      assertEquals(ACCEPTED, pool.offer(A, event(A, 0)));
      waitFor(entered);
      assertEquals(ACCEPTED, pool.offer(A, event(A, 1)));
      assertEquals(FULL, pool.offer(A, event(A, 2)));
      assertEquals(2L * bytes, pool.status(A).bytes());
      assertEquals(ACCEPTED, pool.offer(B, event(B, 0)));
      assertEquals(FULL, pool.offer(C, event(C, 0)));
      assertEquals(READY, pool.status(B).phase());
      assertEquals(CANCELLED, pool.cancel(B));
      assertEquals(ACCEPTED, pool.offer(C, event(C, 0)));
      assertEquals(STAGING, pool.cancel(A));
      release.countDown();
      phase(pool, A, CANCELLED);
      assertEquals(start(A), journal.head());
      phase(pool, C, IDLE);
      assertEquals(1, pool.status(C).committed());
    } finally {
      release.countDown();
    }
    assertTrue(pool.awaitTermination(Duration.ofSeconds(5)));
  }

  @Test void cancellationDuringCallbackDiscardsWholeCandidateAndDoesNotInterrupt() {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var attempts = new AtomicInteger();
    try (var pool = scheduler(1, 1, 1, 8)) {
      register(pool, A, QUOTA, (state, event) -> {
        entered.countDown();
        waitFor(release);
        return count(state, event);
      }, batch -> attempts.incrementAndGet(), new InMemoryJournal());
      pool.offer(A, event(A, 0));
      waitFor(entered);
      assertEquals(COMPUTING, pool.cancel(A));
      release.countDown();
      phase(pool, A, CANCELLED);
      assertNull(pool.status(A).failure());
      assertEquals(0, attempts.get());
      assertEquals(0, pool.status(A).committed());
    } finally {
      release.countDown();
    }
  }

  @Test void unknownFreezesUntilExactLookupAndOldPermitNeverResumes() {
    for (boolean committed : List.of(false, true)) {
      var log = new InMemoryJournal();
      Consumer<PartitionBatch> timeout = batch -> { throw new IllegalStateException("timeout"); };
      if (committed) log.after = timeout;
      else log.before = timeout;
      var retained = new AtomicReference<PartitionBatch>();
      try (var pool = scheduler(1, 1, 0, 1)) {
        var first = register(pool, A, QUOTA, PartitionSchedulerTest::count, retained::set, log);
        pool.offer(A, event(A, 0));
        phase(pool, A, UNKNOWN);
        var pending = pool.status(A).pending();
        assertEquals(retained.get().reference(), pending);
        assertEquals(0, pool.status(A).committed());
        assertEquals(STOPPED, pool.offer(A, event(A, 1)));
        pool.resolve(A, first.lookup(pending));
        assertEquals(UNKNOWN, pool.status(A).phase());
        var wrong = new Attempt(A, start(A), id("wrong"), pending.result());
        assertThrows(IllegalStateException.class,
            () -> pool.resolve(A, new PartitionJournal.Decision(wrong, Outcome.COMMITTED)));
        if (committed) assertEquals(UNKNOWN, pool.cancel(A));

        var owner = new Permit(A.partition(), 2, id("successor"));
        try (var next = log.open(start(A), VERSION, owner)) {
          assertThrows(IllegalStateException.class, () -> pool.register(owner, next.head(), VERSION, 0,
              QUOTA, PartitionSchedulerTest::count, batch -> {}, next));
          var proof = next.lookup(pending);
          assertEquals(committed ? Outcome.COMMITTED : Outcome.NOT_COMMITTED, proof.outcome());
          pool.resolve(A, proof);
          assertEquals(next.head(), pool.status(A).head());
          assertEquals(committed ? 1 : 0, pool.status(A).committed());
          assertEquals(committed ? CANCELLED : RETIRED, pool.status(A).phase());
          assertEquals(STOPPED, pool.offer(A, event(A, 1)));
          assertThrows(IllegalStateException.class, () -> register(pool, A));
          log.before = batch -> {};
          log.after = batch -> {};
          pool.register(owner, next.head(), VERSION, pool.status(A).committed(),
              QUOTA, PartitionSchedulerTest::count, batch -> {}, next);
          assertEquals(FENCED, pool.offer(A, event(A, 0)));
          assertThrows(IllegalStateException.class, () -> pool.resolve(A, proof));
          assertEquals(ACCEPTED, pool.offer(owner, event(owner, next.head().nextPosition())));
          phase(pool, owner, IDLE);
          assertEquals(committed ? 2 : 1, pool.status(owner).committed());
        }
      }
    }
  }

  @Test void oversizedOutputFailsBeforeRetentionAndCannotBlockAnotherLane() {
    try (var pool = scheduler(1, 1, 0, 1)) {
      var attempts = new AtomicInteger();
      register(pool, A, QUOTA, (state, event) -> {
        var point = new PointUpdate(id("point"), VERSION, PartitionUpdate.encode(new byte[600_000]));
        return new Candidate<>(1, new Step(0, Kind.INPUT, event.trigger(), event.source(),
            List.of(), Collections.nCopies(3, point), List.of(), List.of()));
      }, batch -> attempts.incrementAndGet(), new InMemoryJournal());
      register(pool, B);
      assertEquals(ACCEPTED, pool.offer(A, event(A, 0)));
      assertEquals(ACCEPTED, pool.offer(B, event(B, 0)));
      phase(pool, A, FAILED);
      assertEquals("WORKER_BATCH_TOO_LARGE", pool.status(A).failure().getMessage());
      assertEquals(0, attempts.get());
      phase(pool, B, IDLE);
      assertEquals(1, pool.status(B).committed());
    }
  }

  @Test void compareEveryStepUnderHotLoadAndParallelPartitions() {
    for (int threads : List.of(2, 4, 6)) {
      int batchSize = threads == 2 ? 1 : threads;
      var entered = new CountDownLatch(threads);
      var release = new CountDownLatch(1);
      var journals = new LinkedHashMap<Permit, PartitionJournal>();
      try (var pool = scheduler(threads, 2, 6, batchSize)) {
        for (int p = 0; p < threads; p++) {
          var permit = permit("space", "run", "key" + p);
          var active = new AtomicBoolean();
          journals.put(permit, register(pool, permit, QUOTA, (state, event) -> {
            assertTrue(active.compareAndSet(false, true));
            try {
              if (state == 0) {
                entered.countDown();
                waitFor(release);
              }
              assertEquals(state.longValue(), event.position());
              return count(state, event);
            } finally {
              active.set(false);
            }
          }, batch -> {}, new InMemoryJournal()));
          assertEquals(ACCEPTED, pool.offer(permit, event(permit, 0)));
        }
        waitFor(entered);
        for (var permit : journals.keySet()) {
          for (int n = 1; n < 25; n++) assertEquals(ACCEPTED, pool.offer(permit, event(permit, n)));
        }
        release.countDown();
        journals.forEach((permit, journal) -> {
          phase(pool, permit, IDLE);
          assertEquals(25, pool.status(permit).committed());
          assertEquals(1 + 24 / batchSize, journal.head().commitSeq());
          int n = 0;
          for (int seq = 1; seq <= journal.head().commitSeq(); seq++) {
            for (var actual : journal.committed(seq).steps()) {
              assertEquals(count(n, event(permit, n)).step(), actual);
              n++;
            }
          }
          assertEquals(25, n);
        });
      } finally {
        release.countDown();
      }
    }
  }

  @Test void saturatedPoolReservesLowWeightTurnsAndIndependentControlAndRecovery() throws Exception {
    var gate = new CountDownLatch(1);
    var restore = new CountDownLatch(1);
    var low = permit("a", "low", "cold");
    var limits = new Limits(1, 1, 0, 2, new Capacity(8, 8192), LARGE,
        new Capacity(1, 4096), Duration.ofSeconds(1), true);
    var reserves = new Reserves(1, 1, new Capacity(2, 100), new Capacity(1, 1024), 3);
    var order = new CopyOnWriteArrayList<String>();
    var pool = new PartitionScheduler<Integer>(limits, (s, r, v, stage, k) -> k, reserves);
    try (pool) {
      var high = register(pool, A, new Quota(1, 1, Integer.MAX_VALUE), PartitionSchedulerTest::count, batch -> {
        order.add("high");
        waitFor(gate);
      }, new InMemoryJournal());
      register(pool, low, new Quota(1, 1, 1), PartitionSchedulerTest::count,
          batch -> order.add("low"), new InMemoryJournal());
      for (int i = 0; i < 7; i++) assertEquals(ACCEPTED, pool.offer(A, event(A, i)));
      phase(pool, A, STAGING);
      assertEquals(FULL, pool.offer(A, event(A, 7)));
      assertEquals(1, pool.service(A).full());
      assertEquals(ACCEPTED, pool.offer(low, event(low, 0)));
      assertEquals(8, pool.queues().items());
      assertEquals(1, pool.queues().commitSlots());
      assertThrows(IllegalStateException.class, () -> pool.unregister(A));

      var future = pool.recover(90, () -> {
        waitFor(restore);
        return Thread.currentThread().getName();
      });
      assertThrows(RejectedExecutionException.class, () -> pool.recover(11, () -> 1));
      assertTrue(pool.control(() -> Thread.currentThread().getName()).toCompletableFuture()
          .get(5, SECONDS).startsWith("worker-control-"));
      assertEquals(90, pool.queues().recoveryBytes());
      restore.countDown();
      assertTrue(future.toCompletableFuture().get(5, SECONDS).startsWith("worker-recovery-"));
      assertEquals(0, pool.queues().recoveryBytes());
      assertThrows(ExecutionException.class, () -> pool.recover(100, () -> {
        throw new IllegalStateException("missing checkpoint");
      }).toCompletableFuture().get(5, SECONDS));
      assertEquals(0, pool.queues().recovering());

      gate.countDown();
      phase(pool, A, IDLE);
      phase(pool, low, IDLE);
      assertEquals(List.of("high", "high", "high", "low", "high", "high", "high", "high"), order);
      assertEquals(7, pool.service(A).rounds());
      assertTrue(pool.service(low).maxWaitNanos() > 0);
      assertEquals(CANCELLED, pool.control(() -> pool.cancel(A)).toCompletableFuture().get(5, SECONDS));
      assertThrows(IllegalStateException.class, () -> pool.unregister(A));
      high.close();
      assertEquals(7, pool.unregister(A).nextPosition());
      assertEquals(FENCED, pool.offer(A, event(A, 7)));
      register(pool, C);
      assertEquals(ACCEPTED, pool.offer(low, event(low, 1)));
      phase(pool, low, IDLE);
      assertEquals(2, pool.status(low).committed());
    } finally {
      gate.countDown();
      restore.countDown();
    }
    assertTrue(pool.awaitTermination(Duration.ofSeconds(5)));
  }

  @Test void revocationAfterAppendFreezesLateSuccessUntilLookup() {
    var log = new InMemoryJournal();
    var valid = new AtomicBoolean(true);
    log.after = batch -> valid.set(false);
    var access = new PartitionJournal.Access() {
      public void requireWriter(Permit permit) {
        if (!valid.get()) throw new SecurityException("revoked");
      }
      public void requireAccepted(PartitionBatch batch) {}
    };
    try (var pool = scheduler(1, 1, 0, 2);
         var journal = log.open(start(A), VERSION, A, access)) {
      pool.register(A, start(A), VERSION, 0, QUOTA, PartitionSchedulerTest::count, batch -> {}, journal);
      assertEquals(ACCEPTED, pool.offer(A, event(A, 0)));
      phase(pool, A, UNKNOWN);
      assertEquals(0, pool.status(A).committed());
      assertEquals(0, pool.queues().commitSlots());
      assertThrows(IllegalStateException.class, () -> pool.unregister(A));
      var next = new Permit(A.partition(), 2, id("successor"));
      try (var recovered = log.open(start(A), VERSION, next)) {
        pool.resolve(A, recovered.lookup(pool.status(A).pending()));
        assertEquals(RETIRED, pool.status(A).phase());
        journal.close();
        assertEquals(recovered.head(), pool.unregister(A));
      }
    }
  }

  @Test void racingProducersCannotDuplicateHeadOrLoseWakeup() throws Exception {
    var writers = Executors.newFixedThreadPool(4);
    try (var pool = scheduler(4, 2, 2, 4)) {
      var journal = register(pool, A);
      var accepted = new AtomicInteger();
      for (int round = 0; round < 10; round++) {
        int base = 10 * round;
        Runnable push = () -> {
          for (int n = base; n < base + 10; n++) {
            var reply = pool.offer(A, event(A, n));
            if (reply == ACCEPTED) accepted.incrementAndGet();
            else assertEquals(GAP, reply);
          }
        };
        var futures = new ArrayList<Future<?>>();
        for (int i = 0; i < 4; i++) futures.add(writers.submit(push));
        for (var future : futures) future.get(10, SECONDS);
        phase(pool, A, IDLE);
        assertEquals(base + 10, pool.status(A).committed());
      }
      assertEquals(100, accepted.get());
      assertEquals(100, journal.head().nextPosition());
    } finally {
      writers.shutdownNow();
    }
  }

  @Test void runAndSpaceCapsIncludePendingWritesAndSkipBlockedOwners() {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var second = permit("a", "second", "second");
    var third = permit("a", "third", "third");
    var quota = new Quota(2, 1, 1);
    try (var pool = scheduler(2, 3, 0, 1)) {
      register(pool, A, quota, PartitionSchedulerTest::count, batch -> {
        entered.countDown();
        waitFor(release);
      }, new InMemoryJournal());
      register(pool, B, quota, PartitionSchedulerTest::count, batch -> {}, new InMemoryJournal());
      register(pool, second, quota, PartitionSchedulerTest::count, batch -> waitFor(release), new InMemoryJournal());
      register(pool, third, quota, PartitionSchedulerTest::count, batch -> {}, new InMemoryJournal());
      register(pool, C);
      pool.offer(A, event(A, 0));
      waitFor(entered);
      for (var p : List.of(B, second, third, C)) assertEquals(ACCEPTED, pool.offer(p, event(p, 0)));
      phase(pool, C, IDLE);
      assertEquals(READY, pool.status(B).phase());
      assertEquals(READY, pool.status(third).phase());
      release.countDown();
      for (var p : List.of(A, B, second, third)) phase(pool, p, IDLE);
    } finally {
      release.countDown();
    }
  }

  @Test void weightedRunsRotateAcrossSpacesAndRequeueHotPartitionLast() {
    var rotation = new PartitionRotation<String>();
    var high = rotation.register(A.partition(), new Quota(2, 1, 2));
    var normal = rotation.register(permit("a", "normal", "p").partition(), new Quota(2, 1, 1));
    var other = rotation.register(C.partition(), QUOTA);
    assertThrows(IllegalArgumentException.class, () -> rotation.register(B.partition(), QUOTA));
    high.enqueue("hot");
    high.enqueue("warm");
    normal.enqueue("cold");
    other.enqueue("other");
    var order = new ArrayList<String>();
    for (int i = 0; i < 12; i++) {
      var key = rotation.claim();
      order.add(key);
      var run = key.equals("other") ? other : key.equals("cold") ? normal : high;
      run.release();
      run.enqueue(key);
    }
    assertEquals(Collections.nCopies(2, List.of("hot", "other", "warm", "other", "cold", "other"))
        .stream().flatMap(List::stream).toList(), order);
  }

  @Test void byteLimitSplitsContinuousPrefixAndTimerOwnsItsBatch() {
    int bytes = event(A, 0).bytes();
    var limits = new Limits(1, 1, 0, 2, LARGE, LARGE, new Capacity(12, bytes * 2L), Duration.ofSeconds(5), true);
    var gate = new CountDownLatch(1);
    try (var pool = scheduler(limits)) {
      register(pool, B, QUOTA, PartitionSchedulerTest::count, batch -> waitFor(gate), new InMemoryJournal());
      pool.offer(B, event(B, 0));
      var journal = register(pool, A);
      var timer = new Event(3, Kind.TIMER, new Trigger(id("clock"), 0, 10, id("expiry"), id("hot")), "");
      for (var e : List.of(event(A, 0), event(A, 1), event(A, 2), timer, event(A, 3))) {
        assertEquals(ACCEPTED, pool.offer(A, e));
      }
      gate.countDown();
      phase(pool, A, IDLE);
      assertEquals(4, journal.head().commitSeq());
      assertEquals(2, journal.committed(1).steps().size());
      assertEquals(Kind.TIMER, journal.committed(3).steps().get(0).kind());
      assertEquals(4, journal.head().nextPosition());
    } finally {
      gate.countDown();
    }
  }

  @Test void independentKeysTimerAndTimeBudgetEndBatches() {
    for (boolean sequential : List.of(false, true)) {
      var gate = new CountDownLatch(1);
      var limits = new Limits(1, 1, 0, 2, LARGE, LARGE, LARGE,
          sequential ? Duration.ofNanos(1) : Duration.ofSeconds(1), sequential);
      try (var pool = scheduler(limits)) {
        register(pool, B, QUOTA, PartitionSchedulerTest::count, batch -> waitFor(gate), new InMemoryJournal());
        pool.offer(B, event(B, 0));
        var journal = register(pool, A);
        var timer = new Event(2, Kind.TIMER, new Trigger(id("clock"), 0, 10, id("expiry"), id("hot")), "");
        for (var e : List.of(event(A, 0), event(A, 1), timer, event(A, 2))) assertEquals(ACCEPTED, pool.offer(A, e));
        gate.countDown();
        phase(pool, A, IDLE);
        assertEquals(4, journal.head().commitSeq());
        assertEquals(Kind.TIMER, journal.committed(3).steps().get(0).kind());
        assertEquals(3, journal.head().nextPosition());
      } finally {
        gate.countDown();
      }
    }
  }

  @Test void invalidSecondStepOrFailedRetentionCannotPublishFirstStep() {
    for (boolean invalid : List.of(false, true)) {
      var gate = new CountDownLatch(1);
      try (var pool = scheduler(1, 1, 0, 8)) {
        register(pool, B, QUOTA, PartitionSchedulerTest::count, batch -> waitFor(gate), new InMemoryJournal());
        pool.offer(B, event(B, 0));
        var journal = register(pool, A, QUOTA, (state, input) ->
            count(state, invalid ? event(A, 0) : input), batch -> {
              throw new IllegalStateException("storage");
            }, new InMemoryJournal());
        pool.offer(A, event(A, 0));
        pool.offer(A, event(A, 1));
        gate.countDown();
        phase(pool, A, FAILED);
        assertEquals(invalid ? "WORKER_STEP_MISMATCH" : "storage", pool.status(A).failure().getMessage());
        assertEquals(0, pool.status(A).committed());
        assertEquals(2, pool.status(A).items());
        assertEquals(start(A), journal.head());
        assertEquals(STOPPED, pool.offer(A, event(A, 2)));
      } finally {
        gate.countDown();
      }
    }
  }
}
