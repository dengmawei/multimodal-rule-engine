package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory.Paused;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PartitionProjectionTest {
  private static final PartitionBatch FIRST = batch(1, START, "one", input(20, "10", null));
  private static final PartitionBatch SECOND = batch(1, FIRST.reference().result(), "two",
      input(21, "40", "25"), input(22, "20", "30"));

  private static final class Mirror implements PartitionProjection.Mirror {
    Boundary at;
    boolean offline;
    int patches;

    @Override public void reconcile(Permit owner, PartitionSnapshot snapshot, Runnable check) {
      check.run();
      if (offline) throw new PartitionProjection.Unavailable(null);
      at = snapshot.at();
    }

    @Override public void append(Permit owner, PartitionBatch batch) {
      assertEquals(at, batch.predecessor());
      at = batch.reference().result();
      patches++;
      if (offline) throw new PartitionProjection.Unavailable(null);
    }
  }

  private final InMemoryJournal log = new InMemoryJournal();
  private final Mirror mirror = new Mirror();
  private final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();

  private PartitionProjection open(PartitionJournal journal, long epoch, PartitionSnapshot base) {
    return new PartitionProjection(journal, permit(epoch), base.checkpoint(), base.bytes(), mirror, pending::add, 2);
  }

  private static Step timer(long offset, Change... changes) {
    return new Step(23, Kind.TIMER, new Trigger(id("clock"), 0, offset, id("expire"), id("G1")),
        bytes("timer"), List.of(changes), List.of(), List.of(), List.of());
  }

  @Test void checkpointIncludesTimersAndEmptyValuesAndReplayPreservesInputCut() {
    var state = new Change(Store.STATE, id("avg"), id("G1"), id("P101"), "");
    var timer = new Change(Store.TIMER, id("avg"), id("G1"), id("P101"), bytes("100"));
    var remove = new Change(Store.TIMER, id("avg"), id("G1"), id("P101"), null);
    PartitionSnapshot checkpoint;
    try (var journal = log.open(START, VERSION, permit(1))) {
      journal.submit(FIRST);
      journal.submit(SECOND);
      journal.submit(batch(1, journal.head(), "schedule", timer(99, state, timer)));
      var projection = open(journal, 1, PartitionSnapshot.initial(journal));
      checkpoint = projection.checkpoint();
      assertEquals(List.of(state, SECOND.steps().get(0).changes().get(0), timer), checkpoint.cells());
      journal.submit(batch(1, journal.head(), "expire", timer(100, remove)));
    }
    try (var journal = log.open(START, VERSION, permit(2))) {
      var recovered = open(journal, 2, checkpoint);
      assertEquals(List.of(state, SECOND.steps().get(0).changes().get(0)), recovered.restored().cells());
      assertEquals(4, mirror.at.commitSeq());
      assertEquals(23, mirror.at.nextPosition());
      assertEquals(SECOND, journal.committed(2));
      assertEquals(0, mirror.patches);
    }
  }

  @Test void damagedOrForeignCheckpointCannotSeedMirror() {
    try (var journal = log.open(START, VERSION, permit(1))) {
      journal.submit(FIRST);
      var base = PartitionSnapshot.initial(journal);
      var head = PartitionSnapshot.restore(journal, permit(1), base.checkpoint(), base.bytes());
      var invalid = new PartitionSnapshot(head.format(), VERSION, head.at(), List.of());
      assertThrows(Paused.class, () -> PartitionSnapshot.restore(journal, permit(1), head.checkpoint(), invalid.bytes()));
      assertThrows(Paused.class, () -> PartitionSnapshot.restore(journal, permit(1), null, null));
      assertThrows(IllegalStateException.class, () -> open(journal, 2, head));
      var wrong = new Boundary(G1, 1, 21, START.frameDigest());
      assertThrows(Paused.class, () -> open(journal, 1, new PartitionSnapshot(head.format(), VERSION, wrong, head.cells())));
      assertThrows(Paused.class, () -> open(journal, 1, new PartitionSnapshot(head.format(), id("v2"), head.at(), head.cells())));
      assertNull(mirror.at);
    }
  }

  @Test void gapStopsTakeoverBeforeWritingAnyProjection() {
    var broken = new PartitionJournal.Log() {
      @Override public void fenceAndReplay(java.util.function.Consumer<PartitionJournal.Entry> read) {
        read.accept(new PartitionJournal.Entry(PartitionJournal.Entry.FORMAT, permit(1), START, null));
        read.accept(new PartitionJournal.Entry(PartitionJournal.Entry.FORMAT, permit(1), SECOND.reference().result(), SECOND));
      }
      @Override public void append(PartitionJournal.Entry entry, Runnable check) { fail("unexpected grant"); }
      @Override public void close() {}
    };
    var gap = assertThrows(Paused.class, () -> new PartitionJournal(START, VERSION, permit(2), new Access(), broken));
    assertEquals(G1, gap.detail().partition());
    assertEquals(1, gap.detail().fromSeq());
    assertEquals(1, gap.detail().toSeq());
    assertEquals("PARTITION_REPLAY_GAP", gap.detail().reason());
  }

  @Test void lostWriteReplyRequiresFullReconciliationAndColdRestartCannotRenewBudget() {
    try (var journal = log.open(START, VERSION, permit(1))) {
      var projection = open(journal, 1, PartitionSnapshot.initial(journal));
      mirror.offline = true;
      journal.submit(FIRST);
      projection.committed(() -> {});
      pending.remove().run();
      assertEquals(FIRST.reference().result(), mirror.at);
      assertEquals(START, projection.status().applied());
      assertTrue(projection.canAdvance(journal.head()));
      journal.submit(SECOND);
      assertFalse(projection.canAdvance(journal.head()));
    }
    try (var journal = log.open(START, VERSION, permit(2))) {
      var second = open(journal, 2, PartitionSnapshot.initial(journal));
      assertInstanceOf(PartitionProjection.Unavailable.class, second.status().failure());
      assertFalse(second.canAdvance(journal.head()));
      mirror.offline = false;
      second.refresh();
      assertTrue(second.canAdvance(journal.head()));
      assertEquals(journal.head(), mirror.at);
      assertEquals(1, mirror.patches);
    }
  }

  @Test void rejectedIoAndRevokedLeaseDoNotReclassifyCommittedWork() {
    var allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
    var access = new Access() {
      @Override public void requireWriter(Permit owner) {
        if (!allowed.get()) throw new IllegalStateException("revoked");
      }
    };
    try (var journal = new PartitionJournal(START, VERSION, permit(1), access, log)) {
      var base = PartitionSnapshot.initial(journal);
      var projection = new PartitionProjection(journal, permit(1), base.checkpoint(), base.bytes(),
          mirror, task -> { throw new RejectedExecutionException(); }, 10);
      journal.submit(FIRST);
      projection.committed(() -> {});
      assertInstanceOf(RejectedExecutionException.class, projection.status().failure());
      assertFalse(projection.canAdvance(journal.head()));
      allowed.set(false);
      projection.refresh();
      assertEquals("revoked", projection.status().failure().getMessage());
      assertEquals(START, mirror.at);
      assertEquals(Outcome.COMMITTED, journal.lookup(FIRST.reference()).outcome());
    }
  }

  @Test void schedulerPausesAtLimitAndResumesRetainedInputWithoutRecomputation() {
    var capacity = new Capacity(10, 50000);
    var limits = new Limits(1, 1, 1, 1, capacity, capacity, new Capacity(1, 50000), Duration.ofSeconds(1), true);
    var count = new AtomicInteger();
    var owner = permit(1);
    try (var journal = log.open(START, VERSION, owner);
         var scheduler = new PartitionScheduler<Integer>(limits, (s, r, v, t, k) -> G1.partitionId())) {
      var projection = open(journal, 1, PartitionSnapshot.initial(journal));
      var steps = List.of(input(20, "10", null), input(21, "40", "25"), input(22, "20", "30"));
      var release = new CompletableFuture<Void>();
      scheduler.registerRecovered(projection, base -> base.cells().size(), new Quota(1, 1, 1), (prev, event) -> {
        release.orTimeout(5, TimeUnit.SECONDS).join();
        count.incrementAndGet();
        return new Candidate<>(prev + 1, steps.get((int) event.position() - 20));
      }, batch -> {});
      for (var step : steps) {
        assertEquals(Admission.ACCEPTED, scheduler.offer(owner,
            new Event(step.position(), step.kind(), step.trigger(), step.source())));
      }
      release.complete(null);
      await().until(() -> scheduler.status(owner).phase() == Phase.PAUSED);
      assertEquals(2, count.get());
      assertEquals(1, scheduler.status(owner).items());
      scheduler.resumeDelivery(owner);
      assertEquals(Phase.PAUSED, scheduler.resumeProjection(owner));
      assertEquals(1, pending.size());
      pending.remove().run();
      await().until(() -> scheduler.status(owner).phase() == Phase.IDLE);
      pending.forEach(Runnable::run);
      assertEquals(3, mirror.patches);
      assertEquals(3, count.get());
      assertEquals(23, mirror.at.nextPosition());
      assertEquals(journal.head(), mirror.at);
    }
  }
}
