package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.HttpDelivery.Operation.*;
import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.ReceiptPeer.Fault.*;
import static io.gewu.platform.worker.delivery.HttpTarget.Capability.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionUpdate.Output;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.HttpDelivery.*;
import io.gewu.platform.worker.commit.PartitionBatch.Step;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class HttpDeliveryTest {
  private static final Identity A = id("A");
  private final InMemoryJournal log = new InMemoryJournal();

  static Step step(long position, String group) {
    var sample = input(position, "10", Long.toString(position));
    var output = sample.deliveries().get(0);
    var source = output.delivery().result();
    var trigger = new ResultDelivery.Trigger(id("pumps"), 0, position, id("P101"), id(group));
    var result = new ResultDelivery.Result(source.spaceId(), source.runScope(), source.nodeId(),
        trigger, source.portId(), 0);
    var delivery = new ResultDelivery(result, output.delivery().target(), output.delivery().payloadDigest());
    return new Step(position, sample.kind(), trigger, sample.source(), List.of(), List.of(), List.of(),
        List.of(new Output(delivery, output.payload())));
  }

  private HttpDelivery driver(PartitionJournal journal, long epoch, Route route) {
    return new HttpDelivery(journal, permit(epoch), (p, t) -> {}, List.of(route));
  }

  private Result poll(HttpDelivery delivery) throws Exception {
    return delivery.poll(A).toCompletableFuture().get(10, SECONDS);
  }

  @Test void completeProofsAllowFollowersButLostReplyStopsTheChain() throws Exception {
    try (var peer = new ReceiptPeer("A")) {
      var route = new Route(peer.batchClient(), 6, 1024);
      try (var journal = log.open(START, VERSION, permit(1)); var driver = driver(journal, 1, route)) {
        journal.submit(batch(1, START, "chain", step(20, "G1"), step(21, "G2"), step(22, "G1"),
            step(23, "G2"), step(24, "G1"), step(25, "G2")));
        assertThrows(IllegalArgumentException.class, () -> driver.pollRounds(A, 2, 9));
        peer.fault = LOST;
        var lost = driver.pollRounds(A, 2, 3).toCompletableFuture().get(10, SECONDS);
        assertEquals(1, lost.size());
        assertEquals(2, driver.backlog(A).unknown());
        assertEquals(1, peer.posts.get());
      }

      peer.fault = NONE;
      try (var journal = log.open(START, VERSION, permit(2)); var driver = driver(journal, 2, route)) {
        for (int i = 0; i < 2; i++) assertEquals(GET, poll(driver).operation());
        var rounds = driver.pollRounds(A, 2, 3).toCompletableFuture().get(10, SECONDS);
        assertEquals(2, rounds.size());
        assertTrue(rounds.get(0).completedNanos() <= rounds.get(1).completedNanos());
        assertEquals(List.of("20", "21", "22", "23", "24", "25"),
            peer.effects.values().stream().map(ReceiptPeer.Effect::payload).toList());
        assertEquals(new Backlog(0, 0, 0, 0, 6, 6), driver.backlog(A));
        assertEquals(3, peer.posts.get());
      }
    }
  }

  @Test void batchReservesOneHeadPerKeyAndRecoversLostResponseByOriginalAttempt() throws Exception {
    try (var peer = new ReceiptPeer("A")) {
      var route = new Route(peer.batchClient(), 3, 1024);
      try (var journal = log.open(START, VERSION, permit(1)); var driver = driver(journal, 1, route)) {
        journal.submit(batch(1, START, "keys", step(20, "G1"), step(21, "G1"), step(22, "G2")));
        peer.fault = LOST;
        var results = driver.pollBatch(A, 100).toCompletableFuture().get(10, SECONDS);
        assertEquals(2, results.size());
        assertEquals(1, peer.posts.get());
        assertEquals(List.of("20", "22"), peer.effects.values().stream().map(ReceiptPeer.Effect::payload).toList());
        assertEquals(2, driver.backlog(A).unknown());
      }

      peer.fault = NONE;
      try (var recovered = log.open(START, VERSION, permit(2))) {
        assertThrows(IllegalStateException.class, () -> driver(recovered, 2, peer.route(3)));
        try (var driver = driver(recovered, 2, route)) {
          for (int i = 0; i < 2; i++) {
            var queries = driver.pollBatch(A, 100).toCompletableFuture().get(10, SECONDS);
            assertEquals(List.of(GET), queries.stream().map(Result::operation).toList());
            assertEquals(peer.effects.get(queries.get(0).attempt().effectId().value()).attemptId(),
                queries.get(0).attempt().attemptId().value());
          }
          assertEquals(2, driver.backlog(A).confirmed());
          assertEquals(1, peer.posts.get());
          assertEquals(1, driver.pollBatch(A, 100).toCompletableFuture().get().size());
          assertEquals(3, driver.backlog(A).confirmed());
          assertEquals(2, peer.posts.get());
        }
      }
    }
  }

  @Test void separateKeyRangesAreInFlightTogetherAndConflictsAreLocal() throws Exception {
    try (var peer = new ReceiptPeer("A"); var journal = log.open(START, VERSION, permit(1));
         var driver = driver(journal, 1, new Route(peer.batchClient(), 100, 1024))) {
      var steps = java.util.stream.IntStream.range(0, 100)
          .mapToObj(i -> step(20 + i, "G" + i)).toArray(Step[]::new);
      journal.submit(batch(1, START, "wide", steps));
      peer.fault = SLOW;
      var pending = driver.pollBatch(A, 100).toCompletableFuture();
      try {
        await().atMost(3, SECONDS).until(() -> peer.effects.size() == 100);
        assertEquals(2, peer.posts.get());
        assertEquals(100, driver.backlog(A).unknown());
      } finally {
        peer.release.countDown();
      }
      assertEquals(100, pending.get(5, SECONDS).size());
      assertEquals(100, driver.backlog(A).confirmed());

      peer.fault = WRONG_TARGET;
      journal.submit(batch(1, journal.head(), "mismatch", step(120, "G1"), step(121, "G2")));
      var results = driver.pollBatch(A, 100).toCompletableFuture().get(5, SECONDS);
      assertEquals(Hold.CONFLICT, results.get(0).status().hold());
      assertEquals(State.ACKNOWLEDGED, results.get(1).status().progress().state());
    }
  }

  @Test void partialProofCannotAcknowledgeMissingItemOrReleaseItsFollower() throws Exception {
    try (var peer = new ReceiptPeer("A"); var journal = log.open(START, VERSION, permit(1));
         var driver = driver(journal, 1, new Route(peer.batchClient(), 3, 1024))) {
      journal.submit(batch(1, START, "partial", step(20, "G1"), step(21, "G1"), step(22, "G2")));
      peer.fault = ABSENT;
      var results = driver.pollBatch(A, 100).toCompletableFuture().get(10, SECONDS);
      assertEquals(State.UNKNOWN, results.get(0).status().progress().state());
      assertEquals(State.ACKNOWLEDGED, results.get(1).status().progress().state());
      peer.fault = NONE;
      assertEquals(GET, poll(driver).operation());
      assertEquals(2, peer.storedCount.get());
      assertEquals(PUT, poll(driver).operation());
      assertEquals(3, peer.storedCount.get());
    }
  }

  @Test void blockedBatchLeavesOtherTargetAndComputeFreeUntilCapacityIsReached() throws Exception {
    try (var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B");
         var journal = log.open(START, VERSION, permit(1));
         var driver = new HttpDelivery(journal, permit(1), (p, t) -> {},
             List.of(new Route(a.batchClient(), 2, 1024), new Route(b.batchClient(), 2, 1024)))) {
      journal.submit(batch(1, START, "first", input(20, "1", "1")));
      b.fault = SLOW;
      var slow = driver.pollBatch(id("B"), 2).toCompletableFuture();
      try {
        assertTrue(b.stored.await(3, SECONDS));
        assertEquals(BUSY, driver.poll(id("B")).toCompletableFuture().get().operation());
        journal.submit(batch(1, journal.head(), "second", input(21, "2", "2")));
        for (int i = 0; i < 2; i++) driver.pollBatch(A, 2).toCompletableFuture().get(2, SECONDS);
        assertEquals(2, driver.backlog(A).confirmed());
        assertEquals(0, driver.backlog(id("B")).confirmed());
        assertThrows(Full.class, () -> journal.submit(batch(1, journal.head(), "third", input(22, "3", "3"))));
      } finally {
        b.release.countDown();
      }
      assertEquals(State.ACKNOWLEDGED, slow.get(3, SECONDS).get(0).status().progress().state());
    }
  }

  @Test void isolatedKeysPauseOnlyTheConflictingHeadAndReplayCannotChangeBinding() throws Exception {
    try (var peer = new ReceiptPeer("A"); var other = new ReceiptPeer("A")) {
      var route = peer.route(3);
      try (var journal = log.open(START, VERSION, permit(1)); var driver = driver(journal, 1, route)) {
        journal.submit(batch(1, START, "keys", step(20, "G1"), step(21, "G1"), step(22, "G2")));
        peer.fault = WRONG_TARGET;
        assertEquals(Hold.CONFLICT, poll(driver).status().hold());
        peer.fault = NONE;
        assertEquals(State.ACKNOWLEDGED, poll(driver).status().progress().state());
        assertEquals(IDLE, poll(driver).operation());
        assertEquals(List.of("20", "22"), peer.requests.stream().map(ReceiptPeer.Request::payload).toList());
      }

      try (var recovered = log.open(START, VERSION, permit(2))) {
        assertThrows(IllegalStateException.class, () -> driver(recovered, 2, other.route(3)));
        var promoted = new Route(peer.client(FENCED_LOOKUP, 3, 3000), 3, 1024);
        assertThrows(IllegalStateException.class, () -> driver(recovered, 2, promoted));
        try (var driver = driver(recovered, 2, route)) {
          assertEquals(IDLE, poll(driver).operation());
          assertEquals(new Backlog(2, 4, 1, 1, 2, 1), driver.backlog(A));
        }
      }
      assertTrue(other.requests.isEmpty());
    }
  }

  @Test void writeOnlyDirectReceiptAndLostReplyDoNotAuthorizeInquiryOrResend() throws Exception {
    try (var peer = new ReceiptPeer("A"); var journal = log.open(START, VERSION, permit(1));
         var driver = driver(journal, 1, new Route(peer.client(WRITE_ONLY, 1, 3000), 3, 1024))) {
      journal.submit(batch(1, START, "write", step(20, "G1"), step(21, "G1")));
      assertEquals(State.ACKNOWLEDGED, poll(driver).status().progress().state());
      peer.fault = LOST;
      assertEquals(Hold.NO_LOOKUP, poll(driver).status().hold());
      assertEquals(IDLE, poll(driver).operation());
      assertEquals(2, peer.requests.size());
      assertEquals(2, peer.effects.size());
      assertEquals(new Backlog(1, 2, 1, 1, 2, 1), driver.backlog(A));
    }
  }

  @Test void unverifiedNegativeOversizeAndRejectionNeverCreateAnAttempt() throws Exception {
    try (var peer = new ReceiptPeer("A"); var journal = log.open(START, VERSION, permit(1));
         var driver = driver(journal, 1, peer.route(2))) {
      assertThrows(IllegalArgumentException.class, () -> peer.client(LOOKUP, 2, 1000));
      journal.submit(batch(1, START, "errors", step(20, "G1"), step(21, "G2")));
      peer.fault = DROP_BEFORE;
      var first = poll(driver);
      peer.fault = REJECT;
      assertEquals(Hold.REJECTED, poll(driver).status().hold());
      for (var fault : List.of(OVERSIZE, NONE, ABSENT, UNAVAILABLE)) {
        peer.fault = fault;
        var check = poll(driver);
        assertEquals(GET, check.operation());
        assertEquals(first.attempt(), check.attempt());
        assertEquals(State.UNKNOWN, check.status().progress().state());
      }
      assertEquals(new Backlog(2, 4, 2, 1, 2, 0), driver.backlog(A));
      assertTrue(peer.effects.isEmpty());
    }
  }

  @Test void staleNegativeAndBudgetExhaustionStopTheKey() throws Exception {
    for (var fault : List.of(STALE, NONE)) {
      try (var peer = new ReceiptPeer("A"); var journal = new InMemoryJournal().open(START, VERSION, permit(1));
           var driver = driver(journal, 1, new Route(peer.client(FENCED_LOOKUP, 1, 3000), 1, 2))) {
        journal.submit(batch(1, START, "retry", step(20, "G1")));
        peer.fault = DROP_BEFORE;
        assertEquals(PUT, poll(driver).operation());
        peer.fault = fault;
        assertEquals(fault == STALE ? Hold.CONFLICT : Hold.EXHAUSTED, poll(driver).status().hold());
        assertEquals(IDLE, poll(driver).operation());
        assertEquals(2, peer.requests.size());
        assertTrue(peer.effects.isEmpty());
      }
    }
  }

  @Test void revokedCallbackCannotConfirmAndNextOwnerMustQuery() throws Exception {
    try (var peer = new ReceiptPeer("A")) {
      var route = peer.route(2);
      var allowed = new AtomicBoolean(true);
      try (var journal = log.open(START, VERSION, permit(1));
           var driver = new HttpDelivery(journal, permit(1), (p, t) -> {
             if (!allowed.get()) throw new SecurityException();
           }, List.of(route))) {
        journal.submit(batch(1, START, "revoked", step(20, "G1")));
        peer.fault = SLOW;
        var pending = driver.poll(A).toCompletableFuture();
        assertTrue(peer.stored.await(5, SECONDS));
        allowed.set(false);
        peer.release.countDown();
        assertInstanceOf(SecurityException.class,
            assertThrows(ExecutionException.class, () -> pending.get(5, SECONDS)).getCause());
        assertThrows(ExecutionException.class, () -> poll(driver));
      }
      peer.fault = NONE;
      try (var journal = log.open(START, VERSION, permit(2)); var driver = driver(journal, 2, route)) {
        assertEquals(GET, poll(driver).operation());
        assertEquals(1, driver.backlog(A).confirmed());
        assertEquals(2, peer.requests.size());
      }
    }
  }

  @Test void lostCombinedCommitLeavesOnlyFollowersUnknownAndNeverPublishesThem() throws Exception {
    var entries = new ArrayList<PartitionJournal.Entry>();
    var storage = new PartitionJournal.Log() {
      @Override public void fenceAndReplay(Consumer<PartitionJournal.Entry> reader) { entries.forEach(reader); }
      @Override public void append(PartitionJournal.Entry entry, Runnable check) {
        check.run();
        entries.add(entry);
      }
      @Override public void appendAll(List<PartitionJournal.Entry> events, Runnable check) {
        check.run();
        entries.addAll(events);
        if (events.size() == 4) throw new IllegalStateException("COMMIT_REPLY_LOST");
      }
      @Override public void close() {}
    };
    try (var peer = new ReceiptPeer("A")) {
      var route = new Route(peer.batchClient(), 4, 1024);
      try (var journal = new PartitionJournal(START, VERSION, permit(1), new JournalSamples.Access(), storage);
           var driver = driver(journal, 1, route)) {
        journal.submit(batch(1, START, "combined", step(20, "G1"), step(21, "G2"),
            step(22, "G1"), step(23, "G2")));
        var failure = assertThrows(ExecutionException.class,
            () -> driver.pollRounds(A, 2, 2).toCompletableFuture().get(10, SECONDS));
        assertEquals("JOURNAL_DELIVERY_QUERY_REQUIRED", failure.getCause().getMessage());
        assertThrows(IllegalStateException.class, journal::head);
      }

      var reservations = entries.subList(entries.size() - 2, entries.size()).stream()
          .map(entry -> entry.delivery().attempt()).toList();
      try (var journal = new PartitionJournal(START, VERSION, permit(2), new JournalSamples.Access(), storage);
           var driver = driver(journal, 2, route)) {
        assertEquals(new Backlog(2, 4, 2, 0, 4, 2), driver.backlog(A));
        for (int i = 0; i < 2; i++) {
          var result = poll(driver);
          assertEquals(GET, result.operation());
          assertEquals(State.UNKNOWN, result.status().progress().state());
          assertEquals(reservations.get(i), result.attempt());
        }
        assertEquals(1, peer.posts.get());
        assertEquals(2, peer.effects.size());
      }
    }
  }

  @Test void uncertainReservationAndAckAreRecoveredFromTheCommittedPrefix() throws Exception {
    for (var lost : List.of(DeliveryLedger.Action.RESERVE, DeliveryLedger.Action.APPLIED)) {
      var entries = new ArrayList<PartitionJournal.Entry>();
      var storage = new PartitionJournal.Log() {
        @Override public void fenceAndReplay(Consumer<PartitionJournal.Entry> reader) { entries.forEach(reader); }
        @Override public void append(PartitionJournal.Entry entry, Runnable recheck) {
          recheck.run();
          entries.add(entry);
          if (entry.delivery() != null && entry.delivery().action() == lost) throw new IllegalStateException();
        }
        @Override public void close() {}
      };
      try (var peer = new ReceiptPeer("A")) {
        var route = peer.route(1);
        try (var journal = new PartitionJournal(START, VERSION, permit(1), new JournalSamples.Access(), storage);
             var driver = driver(journal, 1, route)) {
          journal.submit(batch(1, START, "failure", step(20, "G1")));
          assertFalse(WorkerPreparationCodec.write(entries.get(0)).contains("\"delivery\""));
          assertThrows(ExecutionException.class, () -> poll(driver));
          assertThrows(IllegalStateException.class, journal::head);
        }
        try (var journal = new PartitionJournal(START, VERSION, permit(2), new JournalSamples.Access(), storage);
             var driver = driver(journal, 2, route)) {
          assertEquals(lost == DeliveryLedger.Action.RESERVE ? GET : IDLE, poll(driver).operation());
          assertEquals(lost == DeliveryLedger.Action.RESERVE ? 0 : 1, driver.backlog(A).confirmed());
          assertEquals(1, peer.requests.size());
        }
      }
    }
  }

  @Test void byteQuotaStopsSchedulerBeforeRetainAndResumesFromOriginalInput() throws Exception {
    var capacity = new Capacity(4, 10000);
    var limits = new Limits(1, 1, 0, 1, capacity, capacity, capacity, Duration.ofSeconds(1), true);
    var retained = new CopyOnWriteArrayList<PartitionBatch>();
    try (var peer = new ReceiptPeer("A"); var journal = log.open(START, VERSION, permit(1));
         var driver = driver(journal, 1, new Route(peer.client(LOOKUP, 1, 3000), 3, 3));
         var pool = new PartitionScheduler<Integer>(limits, (s, r, v, stage, key) -> G1.partitionId())) {
      assertThrows(IllegalArgumentException.class, () -> journal.submit(
          batch(1, START, "oversized", step(20, "G1"), step(21, "G1"))));
      journal.submit(batch(1, START, "full", step(20, "G1")));
      var step = step(21, "G1");
      var event = new Event(21, step.kind(), step.trigger(), step.source());
      pool.register(permit(1), journal.head(), VERSION, 0, new Quota(1, 1, 1),
          (previous, e) -> new Candidate<>(previous + 1, step), retained::add, journal);
      assertEquals(Admission.ACCEPTED, pool.offer(permit(1), event));
      await().until(() -> pool.status(permit(1)).phase() == Phase.THROTTLED);
      assertEquals(Admission.FULL, pool.offer(permit(1), event));
      assertEquals(1, pool.status(permit(1)).items());
      assertTrue(retained.isEmpty());
      assertEquals(State.ACKNOWLEDGED, poll(driver).status().progress().state());
      pool.resumeDelivery(permit(1));
      await().until(() -> pool.status(permit(1)).phase() == Phase.IDLE);
      assertEquals(1, retained.size());
      assertEquals(1, pool.status(permit(1)).committed());
      assertEquals(22, journal.head().nextPosition());
      assertEquals(1, driver.backlog(A).outstanding());
    }
  }
}
