package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PartitionJournalTest {
  private final List<Entry> records = new ArrayList<>();
  private final PartitionJournal.Log log = new PartitionJournal.Log() {
    @Override public void fenceAndReplay(Consumer<Entry> reader) { records.forEach(reader); }
    @Override public void append(Entry entry, Runnable check) {
      check.run();
      records.add(entry);
    }
    @Override public void close() {}
  };

  private PartitionJournal open(long epoch) {
    return new PartitionJournal(START, VERSION, permit(epoch), new Access(), log);
  }

  @Test void reusedComputationHasIdenticalWireBytesAndRejectsAlteredDigest() {
    var state = batch(1, START, "state", input(20, "10", null));
    var outputs = batch(1, START, "effects", input(20, "10", "25"), input(21, "14", "12"));
    var timer = new Step(20, Kind.TIMER, new Trigger(id("clock"), 0, 500, id("expiry"), id("G1")),
        bytes("定时"), List.of(new Change(Store.TIMER, id("avg"), id("G1"), id("expiry"), null)),
        List.of(), List.of(), List.of());
    for (var batch : List.of(state, outputs, batch(1, START, "timer", timer))) {
      var entry = new Entry(Entry.FORMAT, permit(1), batch.reference().result(), batch);
      var actual = KafkaBatchLog.computeBytes(batch.encode());
      assertArrayEquals(WorkerPreparationCodec.write(entry).getBytes(StandardCharsets.UTF_8), actual);
      assertEquals(entry, KafkaBatchLog.canonical(actual, Entry.class));
    }

    var altered = KafkaBatchLog.computeBytes(new PartitionBatch.Encoded(
        outputs.encode().json(), state.reference()));
    assertThrows(RuntimeException.class, () -> KafkaBatchLog.canonical(altered, Entry.class));
  }

  @Test void stateOnlyAndTimerKeepIndependentClocks() {
    var first = batch(1, START, "first", input(20, "10", null));
    var timer = new Step(21, Kind.TIMER, new Trigger(id("clock"), 0, 500, id("expiry"), id("G1")),
        bytes("expiry-500"), List.of(new Change(Store.TIMER, id("avg"), id("G1"), id("expiry"), null),
        new Change(Store.STATE, id("avg"), id("G1"), id("P101"), null)), List.of(), List.of(), List.of());
    var expiry = batch(1, first.reference().result(), "expiry", timer);

    try (var session = open(1)) {
      assertEquals(Outcome.UNKNOWN, session.lookup(first.reference()).outcome());
      assertEquals(Outcome.COMMITTED, session.submit(first).outcome());
      assertEquals(Outcome.COMMITTED, session.submit(expiry).outcome());
      assertEquals(Outcome.COMMITTED, session.submit(first).outcome());
      assertEquals(3, records.size());
      assertEquals(2, session.head().commitSeq());
      assertEquals(21, session.head().nextPosition());
    }

    try (var next = open(2)) {
      assertEquals(expiry, next.committed(2));
      assertThrows(IllegalStateException.class, () -> next.submit(first));
      assertThrows(IllegalStateException.class, () -> next.submit(batch(2, next.head(), "again", timer)));
    }
  }

  @Test void rejectsGapsAlteredContentAndWrongPredecessors() {
    var step = input(20, "10", "25");
    assertThrows(IllegalArgumentException.class, () -> batch(1, START, "skip", step, input(22, "20", "30")));
    assertThrows(IllegalArgumentException.class, () -> batch(1, START, "empty"));
    var wrong = new Step(20, Kind.INPUT, step.trigger(), step.source(), step.changes(), step.points(),
        step.downstream(), input(21, "40", "25").deliveries());
    assertThrows(IllegalArgumentException.class, () -> batch(1, START, "wrong", wrong));

    try (var session = open(1)) {
      var first = batch(1, START, "first", step);
      assertThrows(IllegalStateException.class, () -> session.submit(new PartitionBatch(
          permit(1), START, id("wrong"), id("unknown-codec"), List.of(step))));
      session.submit(first);
      var conflict = batch(1, START, "first", input(20, "11", "25"));
      assertThrows(IllegalStateException.class, () -> session.submit(conflict));
      assertThrows(IllegalStateException.class, () -> session.lookup(conflict.reference()));
      assertThrows(IllegalStateException.class, session::head);
      assertEquals(2, records.size());
    }
    assertThrows(IllegalStateException.class, () -> open(1));
    records.remove(0);
    assertThrows(IllegalStateException.class, () -> open(2));
  }

  @Test void revokedAfterSendFreezesUntilRecoveryWithNewPermit() {
    var first = batch(1, START, "first", input(20, "10", null));
    var access = new Access() {
      int checks;
      @Override public void requireAccepted(PartitionBatch batch) {
        if (++checks == 2) throw new SecurityException("INPUT_REVOKED");
      }
    };
    try (var session = new PartitionJournal(START, VERSION, permit(1), access, log)) {
      var failure = assertThrows(PartitionJournal.Uncertain.class, () -> session.submit(first));
      assertInstanceOf(SecurityException.class, failure.getCause());
      assertEquals(Outcome.UNKNOWN, session.lookup(failure.attempt()).outcome());
      assertThrows(IllegalStateException.class, () -> session.submit(first));
      assertEquals(1, records.size());
    }

    try (var next = open(2)) {
      assertEquals(Outcome.NOT_COMMITTED, next.lookup(first.reference()).outcome());
      assertEquals(START, next.head());
      assertThrows(IllegalArgumentException.class,
          () -> next.lookup(batch(3, START, "future", first.steps().get(0)).reference()));
    }
  }

  @Test void missingCommittedBatchOrDifferentStartBlocksRecovery() {
    try (var session = open(1)) {
      session.submit(batch(1, START, "first", input(20, "10", null)));
      session.submit(batch(1, session.head(), "second", input(21, "40", "25")));
    }
    var wrong = new Boundary(G1, 0, 53, START.frameDigest());
    assertThrows(IllegalStateException.class,
        () -> new PartitionJournal(wrong, VERSION, permit(2), new Access(), log));
    records.remove(1);
    assertThrows(IllegalStateException.class, () -> open(2));
    assertEquals(2, records.size());
  }

  @Test void stateOnlyAtVersionBoundaryResumesAtNextPosition() {
    var start = new Boundary(G1, 0, 53, START.frameDigest());
    try (var current = new PartitionJournal(start, VERSION, permit(4), new Access(), log)) {
      current.submit(batch(4, start, "state-53", input(53, "10", null)));
    }
    try (var next = new PartitionJournal(start, VERSION, permit(5), new Access(), log)) {
      assertEquals(54, next.head().nextPosition());
      assertThrows(IllegalStateException.class, () -> next.submit(batch(5, start, "again", input(53, "10", null))));
      next.submit(batch(5, next.head(), "state-54", input(54, "11", null)));
      assertEquals(55, next.head().nextPosition());
    }
  }

  @Test void transferBarrierCoversStateOnlyCommitAndReplayedHistory() {
    var v4 = new Partition(G1.spaceId(), G1.runScope(), id("v4"), G1.stageId(), G1.partitionId());
    var next = new Permit(v4, 2, id("second"));
    var start = new Boundary(G1, 0, 52, START.frameDigest());
    var first = batch(1, start, "first", input(52, "10", "30"));
    try (var journal = new PartitionJournal(start, VERSION, permit(1), new Access(), log)) {
      journal.submit(first);
      var barrier = new java.util.concurrent.atomic.AtomicBoolean(true);
      var cut = journal.cut(permit(1), barrier);
      assertEquals(2, cut.deliveries().size());
      assertThrows(IllegalStateException.class, () -> journal.submit(first));
      var other = new Partition(G1.spaceId(), G1.runScope(), id("v4"), G1.stageId(), id("p1"));
      assertThrows(IllegalArgumentException.class, () -> journal.transfer(barrier, cut, new Permit(other, 2, id("wrong"))));
      journal.transfer(barrier, cut, next);
      var silent = new PartitionBatch(next, journal.head(), id("silent"), VERSION, List.of(input(53, "11", null)));
      assertThrows(IllegalStateException.class, () -> journal.submit(silent));
      barrier.set(false);
      assertThrows(IllegalStateException.class, () -> journal.submit(first));
      journal.submit(silent);

      var reverse = new java.util.concurrent.atomic.AtomicBoolean(true);
      var second = journal.cut(next, reverse);
      assertTrue(second.stateOnly());
      assertEquals(53, second.lastPosition());
      assertEquals(2, second.deliveries().size());
      journal.transfer(reverse, second, permit(3));
      reverse.set(false);
      assertEquals(54, journal.head().nextPosition());
    }
    try (var journal = new PartitionJournal(start, VERSION, permit(4), new Access(), log)) {
      var snapshot = PartitionSnapshot.initial(journal).advance(journal, journal.head());
      assertEquals(bytes("11"), snapshot.cells().get(0).replacement());
      assertEquals(Outcome.COMMITTED, journal.lookup(first.reference()).outcome());
      journal.submit(batch(4, journal.head(), "resumed", input(54, "12", null)));
      assertEquals(55, journal.head().nextPosition());
    }
  }

  @Test void refusesGrantBeforeFencingWhenControlDeniesAccess() {
    var denied = new Access() {
      @Override public void requireWriter(Permit permit) { throw new SecurityException(); }
    };
    assertThrows(SecurityException.class, () -> new PartitionJournal(START, VERSION, permit(1), denied, log));
    assertTrue(records.isEmpty());
  }
}
