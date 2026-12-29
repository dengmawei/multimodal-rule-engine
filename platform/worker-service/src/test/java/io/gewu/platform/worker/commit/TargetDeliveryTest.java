package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.commit.DeliveryJournal.*;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TargetDeliveryTest extends TargetFixture {
  private final Peer fast = new Peer(left);
  private final Peer slow = new Peer(right);

  TargetDeliveryTest() throws IOException {}

  private class Peer implements DeliveryEndpoint {
    final Binding binding;
    final List<RuntimeDelivery> writes = new ArrayList<>();
    final List<RuntimeDelivery> lookups = new ArrayList<>();
    Finding answer = CONFIRMED;
    boolean revokeInFlight;

    Peer(Binding binding) { this.binding = binding; }

    @Override public ResultDelivery.Target target() { return TargetDeliveryTest.this.target(binding); }
    @Override public Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] payload,
                                    Runnable authorize) {
      authorize.run();
      assertArrayEquals(TargetDeliveryTest.this.payload, payload);
      writes.add(attempt);
      if (revokeInFlight) authorized = false;
      return evidence();
    }
    @Override public Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
      authorize.run();
      lookups.add(attempt);
      return evidence();
    }
    Evidence evidence() { return new Evidence(answer, answer == CONFIRMED ? new Identity("receipt") : null); }
  }

  private TargetDelivery open(DeliveryJournal journal, Limits flight, Limits backlog, Limits shared) {
    return new TargetDelivery(journal, this, shared, Map.of(
        left, new Route(fast, one, many), right, new Route(slow, flight, backlog)));
  }

  @Test void twentyItemBatchesCanCommitPastOneHundredUnresolvedAttempts() throws IOException {
    var trace = new ArrayList<String>();
    var hundred = new Limits(100, 100L * bytes);
    var durable = new Limits(120, 120L * bytes);
    var shared = new Limits(140, 140L * bytes);
    try (var log = journal(1)) {
      var delivery = open(log, hundred, durable, shared);
      var head = start;
      slow.answer = UNKNOWN;
      for (int round = 0; round < 7; round++) {
        var rows = new Calculation[20];
        for (int i = 0; i < rows.length; i++) {
          int n = round * rows.length + i;
          rows[i] = calculation("U" + n, "meter-" + n, a.target(), b.target());
        }
        var next = add(head, rows);
        if (round == 6) {
          assertEquals(right, assertThrows(Full.class, () -> reserve(delivery, next)).binding());
          assertEquals(head, log.scanned());
          assertEquals(120, delivery.status(left).confirmed());
          assertEquals(100, delivery.status(right).unknown());
          assertEquals(120, delivery.status(right).backlog().items());
          trace.add("paused before " + next.commitSeq() + " at " + head.commitSeq());

          slow.answer = CONFIRMED;
          for (int i = 0; i < 20; i++) delivery.poll(right, LOOKUP).orElseThrow();
        }
        delivery.scan(reserve(delivery, next));
        for (int i = 0; i < 20; i++) {
          delivery.poll(left, SEND).orElseThrow();
          delivery.poll(right, SEND);
        }
        head = next;
        trace.add("batch=" + head.commitSeq() + " A=" + delivery.status(left) + " B=" + delivery.status(right));
      }

      for (int i = 0; i < 80; i++) delivery.poll(right, LOOKUP).orElseThrow();
      for (int i = 0; i < 20; i++) delivery.poll(right, SEND).orElseThrow();
      assertEquals(head, log.releaseThrough());
      assertEquals(140, fast.writes.size());
      assertEquals(140, slow.writes.size());
      assertEquals(140, slow.writes.stream().map(RuntimeDelivery::effectId).distinct().count());
      assertEquals(slow.writes.subList(0, 100), slow.lookups);
      trace.add("drained A=" + delivery.status(left) + " B=" + delivery.status(right));
      Files.write(Path.of("target/target-window.txt"), trace);
    }
  }

  @Test void wholeBatchRespectsTargetBytesSharedCountAndStorageReserve() {
    var next = add(original, calculation("U02", "alarm", a.target(), b.target()));
    for (var shared : List.of(new Limits(3, 8L * bytes), new Limits(4, 4L * bytes - 1), many)) {
      events.clear();
      try (var log = journal(1)) {
        var limit = shared == many ? new Limits(3, 2L * bytes - 1) : many;
        var delivery = open(log, one, limit, shared);
        storage = false;
        assertEquals("UNSAFE_RETENTION", assertThrows(IllegalStateException.class,
            () -> reserve(delivery, original)).getMessage());
        assertNull(delivery.reserved());

        storage = true;
        assertEquals(original, reserve(delivery, original));
        assertEquals(new Usage(2, 2L * bytes), delivery.reserved().total());
        assertEquals(RESTORE_COMMITTED, delivery.scan(original));
        var full = assertThrows(Full.class, () -> reserve(delivery, next));
        assertEquals(shared == many ? right : null, full.binding());
        assertNull(delivery.reserved());
        assertEquals(original, log.scanned());
        assertEquals(1, delivery.status(left).backlog().items());
        assertEquals(1, delivery.status(right).backlog().items());

        delivery.poll(right, SEND).orElseThrow();
        assertEquals(next, reserve(delivery, next));
        delivery.scan(next);
        assertEquals(new Usage(3, 3L * bytes), delivery.backlog());
      }
    }
  }

  @Test void unknownCommitKeepsReservationAndOnlyOriginalMayReleaseIt() {
    try (var log = journal(1)) {
      var delivery = open(log, one, many, many);
      reserve(delivery, original);
      answer = Outcome.UNKNOWN;
      assertEquals(QUERY_ORIGINAL, delivery.scan(original));
      assertThrows(IllegalStateException.class, () -> reserve(delivery, original));
      assertThrows(IllegalStateException.class, () -> delivery.scan(add(original)));
      assertEquals(original, delivery.reserved().original());
      assertTrue(delivery.poll(left, SEND).isEmpty());

      answer = Outcome.NOT_COMMITTED;
      assertEquals(RECHECK_FOR_RETRY, delivery.scan(original));
      assertNull(delivery.reserved());
      assertEquals(start, log.scanned());
      assertEquals(original, reserve(delivery, original));
    }
  }

  @Test void byteWindowBlocksNewWritesButAllowsOriginalLookupAndDeduplicatesReplay() {
    try (var log = journal(1)) {
      var delivery = open(log, new Limits(2, bytes), many, many);
      var next = add(original, calculation("U02", "meter", b.target()));
      delivery.scan(original);
      delivery.scan(next);
      var queued = delivery.observe(right);
      assertEquals(original, queued.oldest().committed());
      assertEquals(2, queued.status().backlog().items());
      slow.answer = UNKNOWN;
      delivery.poll(right, SEND).orElseThrow();
      var unknown = delivery.observe(right);
      assertEquals(queued.oldest(), unknown.oldest());
      assertTrue(unknown.oldestMillis() >= queued.oldestMillis());
      assertEquals(1, unknown.status().unknown());
      assertTrue(delivery.poll(right, SEND).isEmpty());
      assertEquals(new Usage(1, bytes), delivery.status(right).inFlight());
      assertEquals(1, reads);

      slow.answer = CONFLICT;
      assertEquals(CONFLICT, delivery.poll(right, LOOKUP).orElseThrow().evidence().finding());
      assertEquals(1, delivery.status(right).unknown());
      slow.answer = CONFIRMED;
      delivery.poll(right, LOOKUP).orElseThrow();
      assertEquals(List.of(b, b), slow.lookups);
      assertEquals(List.of(b), slow.writes);
      assertEquals(1, reads);
      assertEquals(next, delivery.observe(right).oldest().committed());
      delivery.poll(right, SEND).orElseThrow();
      assertNull(delivery.observe(right).oldest());
      var duplicate = add(next, calculation("U02", "meter", b.target()));
      reserve(delivery, duplicate);
      assertEquals(new Usage(0, 0), delivery.reserved().total());
      delivery.scan(duplicate);
      assertEquals(2, delivery.status(right).confirmed());
      assertTrue(delivery.poll(right, SEND).isEmpty());
    }
  }

  @Test void unresolvedAlarmBlocksRecoveryOfSameKeyButAnotherMeterCanFinish() {
    var second = add(original, calculation("U01", "alarm-recovery", b.target()),
        calculation("U02", "meter", b.target()));
    try (var log = journal(1)) {
      var delivery = open(log, many, many, many);
      delivery.scan(original);
      delivery.scan(second);
      slow.answer = UNKNOWN;
      delivery.poll(right, SEND).orElseThrow();
      slow.answer = CONFIRMED;
      var meter = delivery.poll(right, SEND).orElseThrow();
      assertEquals("U02", log.item(meter.attempt().effectId()).responsibility().key().value().value());
      assertTrue(delivery.poll(right, SEND).isEmpty());
      assertEquals(start, log.progress(right).releaseThrough());
    }
    try (var log = journal(2)) {
      var delivery = open(log, many, one, one);
      assertEquals(2, delivery.status(right).backlog().items());
      assertTrue(delivery.poll(right, SEND).isEmpty());
      delivery.poll(right, LOOKUP).orElseThrow();
      assertEquals(List.of(b), slow.lookups);
      delivery.poll(right, SEND).orElseThrow();
      assertEquals(3, delivery.status(right).confirmed());
      assertEquals(3, slow.writes.size());
      assertEquals(second, log.progress(right).releaseThrough());
    }
  }

  @Test void revokedBetweenRegistrationAndNetworkNeverSendsOrFabricatesSuccess() {
    try (var log = journal(1)) {
      var delivery = open(log, one, many, many);
      delivery.scan(original);
      revokeAfterReserve = true;
      assertThrows(IllegalStateException.class, () -> delivery.poll(right, SEND));
      assertThrows(IllegalStateException.class, () -> delivery.poll(right, LOOKUP));
      assertEquals(1, delivery.status(right).unknown());
      assertEquals(b, log.item(b.effectId()).attempts().get(0).delivery());
      assertTrue(slow.writes.isEmpty());
      assertTrue(slow.lookups.isEmpty());

      authorized = true;
      writer = false;
      assertThrows(IllegalStateException.class, () -> delivery.poll(left, SEND));
      assertTrue(fast.writes.isEmpty());
      assertEquals(2, delivery.backlog().items());
    }
  }

  @Test void revokeDoesNotInvalidateTheProofOfAnAlreadySentRequest() {
    try (var log = journal(1)) {
      var delivery = open(log, one, many, many);
      delivery.scan(original);
      var next = add(original, calculation("U02", "alarm", a.target()));
      delivery.scan(next);
      fast.revokeInFlight = true;

      assertEquals(CONFIRMED, delivery.poll(left, SEND).orElseThrow().evidence().finding());
      assertThrows(IllegalStateException.class, () -> delivery.poll(left, SEND));
      assertEquals(1, fast.writes.size());
      assertEquals(1, delivery.status(left).confirmed());
      assertEquals(1, delivery.status(left).backlog().items());
      assertEquals(original, log.progress(left).releaseThrough());
    }
  }

  @Test void lostRegistrationRequiresReplayAndNeverResendsAnUnknown() {
    try (var log = journal(1)) {
      var delivery = open(log, one, many, many);
      delivery.scan(original);
      loseReservation = true;
      assertThrows(IllegalStateException.class, () -> delivery.poll(right, SEND));
      assertThrows(IllegalStateException.class, delivery::backlog);
    }
    try (var log = journal(2)) {
      var delivery = open(log, one, many, many);
      assertTrue(delivery.poll(right, SEND).isEmpty());
      slow.answer = NOT_APPLIED;
      delivery.poll(right, LOOKUP).orElseThrow();
      assertEquals(List.of(b), slow.lookups);
      assertTrue(delivery.poll(right, SEND).isEmpty());
      assertTrue(slow.writes.isEmpty());
      assertEquals(1, delivery.status(right).unknown());
    }
  }

  @Test void routeMismatchAndCorruptPayloadFailClosed() {
    try (var log = journal(1)) {
      assertThrows(IllegalArgumentException.class, () ->
          new TargetDelivery(log, this, many, Map.of(right, new Route(fast, one, many))));
      var delivery = open(log, one, many, many);
      delivery.scan(original);
      payload[0]++;
      assertThrows(IllegalArgumentException.class, () -> delivery.poll(left, SEND));
      assertEquals(0, delivery.status(left).inFlight().items());
      assertEquals(1, delivery.status(left).backlog().items());
      assertTrue(log.item(a.effectId()).attempts().isEmpty());
      assertTrue(fast.writes.isEmpty());
    }
  }
}
