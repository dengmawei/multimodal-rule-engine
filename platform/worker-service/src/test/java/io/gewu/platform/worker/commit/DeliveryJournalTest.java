package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.*;
import static io.gewu.platform.worker.commit.DeliverySamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.worker.commit.DeliveryJournal.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding;
import io.gewu.platform.worker.delivery.PointEndpoint;
import io.gewu.platform.worker.delivery.TargetDelivery;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DeliveryJournalTest {
  private final DeliverySamples source = new DeliverySamples(VECTORS);
  private final Boundary start = source.start;
  private final Boundary first = source.original;
  private final RuntimeDelivery a = source.a;
  private final RuntimeDelivery b = source.b;
  private final byte[] payload = source.payload;
  private final List<Event> events = new ArrayList<>();
  private boolean timeout;
  private final Log log = new Log() {
    @Override public void fenceAndReplay(Consumer<Event> reader) { events.forEach(reader); }
    @Override public void append(Event event, Runnable recheck) {
      recheck.run();
      events.add(event);
      if (timeout) throw new IllegalStateException("LOST_REPLY");
    }
    @Override public void close() {}
  };

  DeliveryJournalTest() throws IOException {}

  private DeliveryJournal open(long epoch) { return new DeliveryJournal(start, epoch, source, log); }

  private static TargetDelivery delivery(DeliveryJournal journal, Binding binding, PointEndpoint point,
                                         Map<Target, byte[]> originals) {
    var limits = new TargetDelivery.Limits(1, 8192);
    var access = new TargetDelivery.Access() {
      @Override public int size(Target target) { return originals.get(target).length; }
      @Override public byte[] read(Target target) { return originals.get(target); }
      @Override public void requireDelivery(Binding expected, io.gewu.platform.worker.delivery.DeliveryEndpoint actual,
                                            TargetDelivery.Operation operation) {
        assertEquals(binding, expected);
        assertSame(point, actual);
      }
      @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {}
    };
    return new TargetDelivery(journal, access, limits, Map.of(binding, new TargetDelivery.Route(point, limits, limits)));
  }

  @Test void residentHistoryNeverSettlesAttemptOrReactivatesExpiredPoint() {
    var target = PointStreamTest.BINDING.target();
    var revision = PointStreamTest.BINDING.revision();
    var partition = start.partition();
    var point = new MultiRoleSnapshot.BusinessPointKey(partition.spaceId(), JournalSamples.id("G1"),
        JournalSamples.id("mean"));
    var route = new PointStream.Binding(target, point, revision, PointStreamTest.BINDING.node(),
        "temperature", 15000, Set.of());
    var writer = new PartitionCommit.Partition(partition.spaceId(), partition.runScope(), partition.version(),
        JournalSamples.id("point"), partition.partitionId());
    var origin = new PartitionCommit.Boundary(writer, 0, 0, start.frameDigest());
    var points = new InMemoryJournal();
    var gate = new PointStream.Access() {
      public void requireWrite(PartitionCommit.Permit owner, PointStream.Binding binding) {
        assertEquals(route, binding);
      }
      public void requireRead(PartitionCommit.Permit owner, PointStream.Binding binding, Identity reader) {
        assertEquals(route, binding);
      }
    };
    try (var journal = open(1)) {
      var lane = source.calculation("G1", "first", b.target());
      var binding = new Binding(partition, lane.results().get(0).nodeId(), lane.results().get(0).portId(),
          target, revision);
      var owner = new PartitionCommit.Permit(writer, 1, JournalSamples.id("one"));
      var originals = new HashMap<Target, byte[]>();
      RuntimeDelivery original = null;
      try (var producer = points.open(origin, JournalSamples.VERSION, owner)) {
        var endpoint = new PointEndpoint(journal, binding, producer, owner, List.of(route), gate, 32, true);
        var delivery = delivery(journal, binding, endpoint, originals);
        for (int index = 0; index < 2; index++) {
          var result = "point-" + index;
          var seed = source.calculation("G1", result, b.target());
          var output = RuntimeIdentities.outputId(partition, seed.key(), seed.results().get(0));
          var bytes = PartitionUpdate.decode(PointStreamTest.sample(index, index, 10 + index, "25",
              output).points().get(0).payload());
          var destination = new Target(target, revision, JournalSamples.id(result), PackageDigest.ofBytes(bytes));
          originals.put(destination, bytes);
          delivery.scan(source.add(journal.scanned(), source.calculation("G1", result, destination)));
          var item = journal.items(binding, index, 1).get(0).responsibility();
          var sent = delivery.poll(binding, TargetDelivery.Operation.SEND).orElseThrow();
          var attempt = sent.attempt();
          var answer = sent.evidence();
          if (index == 0) {
            assertEquals(Finding.CONFIRMED, answer.finding());
            assertTrue(endpoint.expire(PointStreamTest.at(25)));
          } else {
            original = attempt;
            assertEquals(Finding.NOT_APPLIED, answer.finding());
            assertNull(answer.receipt());
            assertTrue(delivery.poll(binding, TargetDelivery.Operation.SEND).isEmpty());
            assertEquals(1, delivery.status(binding).confirmed());
            assertEquals(1, delivery.status(binding).unknown());
            assertEquals(1, delivery.backlog().items());
            assertEquals(answer, endpoint.write(item, attempt, bytes, () -> {}));
            assertEquals(3, producer.head().commitSeq());
          }
        }
      }

      var next = new PartitionCommit.Permit(writer, 2, JournalSamples.id("two"));
      try (var producer = points.open(origin, JournalSamples.VERSION, next)) {
        var endpoint = new PointEndpoint(journal, binding, producer, next, List.of(route), gate, 32, true);
        var attempt = Objects.requireNonNull(original);
        var item = journal.item(attempt.effectId()).responsibility();
        assertThrows(SecurityException.class,
            () -> endpoint.lookup(item, attempt, () -> { throw new SecurityException(); }));
        var delivery = delivery(journal, binding, endpoint, originals);
        assertTrue(delivery.poll(binding, TargetDelivery.Operation.SEND).isEmpty());
        var lookup = delivery.poll(binding, TargetDelivery.Operation.LOOKUP).orElseThrow();
        assertEquals(attempt, lookup.attempt());
        assertEquals(Finding.NOT_APPLIED, lookup.evidence().finding());
        assertEquals(1, delivery.backlog().items());
        assertEquals(1, journal.progress(binding).confirmed());
        assertEquals(1, journal.progress(binding).inFlight());
        assertEquals(1, journal.item(attempt.effectId()).attempts().size());
        assertEquals(3, producer.head().commitSeq());
        assertEquals(2, endpoint.stream().read(point, PointStreamTest.READER, producer.head(), 0, 10).head());
      }
    }
  }

  @Test void interruptedLookupAndWrongAnswerCannotSubstituteAnotherFrame() throws IOException {
    var wrong = new Boundary(first.partition(), first.ownerEpoch(), first.commitSeq(), start.frameDigest());
    var interrupted = new DeliverySamples(VECTORS) {
      @Override public Lookup lookup(Boundary ref) {
        assertEquals(Kind.SCAN, events.get(events.size() - 1).kind());
        throw new IllegalStateException("LOOKUP_UNAVAILABLE");
      }
    };
    try (var journal = new DeliveryJournal(start, 1, interrupted, log)) {
      assertEquals("LOOKUP_UNAVAILABLE", assertThrows(IllegalStateException.class,
          () -> journal.scan(first)).getMessage());
    }

    var mismatched = new DeliverySamples(VECTORS) {
      @Override public Lookup lookup(Boundary ref) { return new Lookup(2, wrong, Outcome.COMMITTED); }
    };
    try (var journal = new DeliveryJournal(start, 2, mismatched, log)) {
      assertEquals(first, journal.unresolved());
      assertThrows(IllegalArgumentException.class, () -> journal.scan(first));
      assertTrue(journal.bindings().isEmpty());
      assertEquals(start, journal.releaseThrough());
    }

    try (var journal = open(3)) {
      assertThrows(IllegalStateException.class, () -> journal.scan(wrong));
      assertEquals(RESTORE_COMMITTED, journal.scan(first));
      var proof = new Lookup(2, first, Outcome.COMMITTED);
      source.codec.requireDelivery(source.frame, proof, journal.reserve(a.effectId(), payload));
      source.codec.requireDelivery(source.frame, proof, journal.reserve(b.effectId(), payload));
    }
  }

  @Test void scanReplyLostAfterCommitRebuildsBothItemsExactlyOnce() {
    try (var journal = open(1)) {
      source.answer = Outcome.UNKNOWN;
      journal.scan(first);
      source.answer = Outcome.COMMITTED;
      timeout = true;
      assertEquals("LOST_REPLY", assertThrows(IllegalStateException.class,
          () -> journal.scan(first)).getMessage());
      assertThrows(IllegalStateException.class, journal::bindings);
    }

    timeout = false;
    try (var journal = open(2)) {
      assertNull(journal.unresolved());
      assertEquals(first, journal.scanned());
      assertEquals(RESTORE_COMMITTED, journal.scan(first));
      assertEquals(2, journal.bindings().size());
      for (var binding : journal.bindings()) {
        assertEquals(1, journal.progress(binding).pending());
        assertEquals(1, journal.items(binding, 0, 10).size());
      }
      assertEquals(start, journal.releaseThrough());
    }
  }

  @Test void unknownLocksExactOriginalEvenBeforeAnyBindingExists() {
    source.answer = Outcome.UNKNOWN;
    try (var journal = open(1)) {
      assertEquals(QUERY_ORIGINAL, journal.scan(first));
      assertEquals(start, journal.scanned());
      assertTrue(journal.bindings().isEmpty());
      assertThrows(IllegalArgumentException.class, () -> journal.reserve(b.effectId(), payload));
    }

    try (var journal = open(2)) {
      assertEquals(first, journal.unresolved());
      var other = new Boundary(first.partition(), first.ownerEpoch(), first.commitSeq(), start.frameDigest());
      assertThrows(IllegalStateException.class, () -> journal.scan(other));
      assertThrows(IllegalStateException.class, () -> journal.scan(source.add(first)));
      assertEquals(List.of(first), source.queries);

      source.answer = Outcome.NOT_COMMITTED;
      assertEquals(RECHECK_FOR_RETRY, journal.scan(first));
      assertNull(journal.unresolved());
      assertEquals(start, journal.releaseThrough());
      assertTrue(journal.bindings().isEmpty());
      source.answer = Outcome.COMMITTED;
      assertEquals(RESTORE_COMMITTED, journal.scan(source.add(start)));
      assertTrue(journal.bindings().isEmpty());
    }
  }

  @Test void holesAndKeyOrderSurviveRebuildAndZeroOutputBatches() {
    var second = source.add(first, source.calculation("U02", "second", b.target()));
    var third = source.add(second, source.calculation("U01", "third", b.target()));
    var fourth = source.add(third, source.calculation("U04", "fourth", b.target()));
    var empty = source.add(fourth);
    Binding lane;
    Identity blocked;
    List<Item> before;

    try (var journal = open(1)) {
      for (var ref : List.of(first, second, third, fourth, empty)) journal.scan(ref);
      var other = journal.item(a.effectId()).responsibility().binding();
      lane = journal.item(b.effectId()).responsibility().binding();
      assertEquals(2, journal.bindings().size());
      journal.reserve(a.effectId(), payload);
      journal.reconcile(a);
      assertEquals(empty, journal.progress(other).releaseThrough());

      assertEquals(b, journal.reserve(b.effectId(), payload));
      journal.reconcile(b);
      var rest = journal.items(lane, 1, 3);
      blocked = rest.get(1).responsibility().effectId();
      assertThrows(IllegalStateException.class, () -> journal.reserve(blocked, payload));
      for (var i : List.of(0, 2)) {
        var attempt = journal.reserve(rest.get(i).responsibility().effectId(), payload);
        journal.reconcile(confirm(attempt));
      }

      before = journal.items(lane, 0, 4);
      assertEquals(new Progress(empty, null, start, new Position(first, 1), 1, 1, 2), journal.progress(lane));
      assertEquals(start, journal.releaseThrough());
    }

    try (var recovered = open(2)) {
      assertEquals(before, recovered.items(lane, 0, 100));
      for (var item : before)
        assertThrows(IllegalStateException.class, () -> recovered.reserve(item.responsibility().effectId(), payload));

      recovered.reconcile(source.queried);
      recovered.reconcile(source.queried);
      assertEquals(second, recovered.releaseThrough());
      assertEquals(new Position(third, 0), recovered.progress(lane).firstOpen());
      recovered.reconcile(confirm(recovered.reserve(blocked, payload)));
      assertEquals(new Progress(empty, null, empty, null, 0, 0, 4), recovered.progress(lane));
      assertEquals(empty, recovered.releaseThrough());
    }
  }

  @Test void lostRegistrationAndConfirmationRepliesFenceSessionUntilReplay() {
    try (var journal = open(1)) {
      journal.scan(first);
      timeout = true;
      assertEquals("LOST_REPLY", assertThrows(IllegalStateException.class,
          () -> journal.reserve(b.effectId(), payload)).getMessage());
      assertThrows(IllegalStateException.class, journal::releaseThrough);
      assertThrows(IllegalStateException.class, () -> journal.reserve(a.effectId(), payload));
    }

    timeout = false;
    try (var recovered = open(2)) {
      assertEquals(List.of(new Attempt(b, null)), recovered.item(b.effectId()).attempts());
      assertThrows(IllegalStateException.class, () -> recovered.reserve(b.effectId(), payload));
      timeout = true;
      assertThrows(IllegalStateException.class, () -> recovered.reconcile(source.queried));
      assertThrows(IllegalStateException.class, recovered::scanned);
    }

    timeout = false;
    try (var recovered = open(3)) {
      assertEquals(List.of(new Attempt(source.queried, null)), recovered.item(b.effectId()).attempts());
      assertEquals(start, recovered.releaseThrough());
    }
  }

  @Test void checkPayloadOriginalAndConflictingReceiptsBeforeChangingProgress() {
    try (var journal = open(1)) {
      journal.scan(first);
      assertThrows(IllegalArgumentException.class, () -> journal.reserve(b.effectId(), new byte[0]));
      assertThrows(IllegalStateException.class, () -> journal.reconcile(a));
      assertEquals(b, journal.reserve(b.effectId(), payload));
      var wrong = new RuntimeDelivery(2, first, b.outputId(), a.target(), b.effectId(),
          1, b.attemptId(), a.confirmation());
      assertThrows(IllegalArgumentException.class, () -> journal.reconcile(wrong));
      assertThrows(IllegalStateException.class, () -> journal.exclude(b, new Identity("no-proof")));
      journal.reconcile(source.queried);
      assertThrows(IllegalArgumentException.class, () -> journal.reconcile(confirm(b)));
      assertEquals(List.of(new Attempt(source.queried, null)), journal.item(b.effectId()).attempts());
    }
  }

  @Test void retryNeedsFencedNegativeAndRetainsBothAttempts() throws IOException {
    var proof = new Identity("target-fenced");
    var authorized = new DeliverySamples(VECTORS) {
      @Override public void requireExcluded(RuntimeDelivery original, Identity ref) {
        assertEquals(b, original);
        assertEquals(proof, ref);
      }
    };

    try (var journal = new DeliveryJournal(start, 1, authorized, log)) {
      journal.scan(first);
      journal.reserve(b.effectId(), payload);
      journal.exclude(b, proof);
      assertThrows(IllegalStateException.class, () -> journal.reconcile(source.queried));
      var second = journal.reserve(b.effectId(), payload);
      assertEquals(2, second.attemptNo());
      assertNotEquals(b.attemptId(), second.attemptId());
      assertThrows(IllegalArgumentException.class, () -> journal.reconcile(source.queried));
      journal.reconcile(confirm(second));
    }

    try (var recovered = open(2)) {
      var history = recovered.item(b.effectId()).attempts();
      assertEquals(2, history.size());
      assertEquals(new Attempt(b, proof), history.get(0));
      assertEquals(RuntimeDelivery.Status.ACKNOWLEDGED, history.get(1).delivery().status());
    }
  }

  @Test void duplicateEffectsKeepFirstPositionAndConflictRejectsEntireBatch() {
    try (var journal = open(1)) {
      journal.scan(first);
      journal.reserve(b.effectId(), payload);
      var copy = source.add(first, source.frame.calculations().get(0));
      journal.scan(copy);
      journal.scan(copy);
      var lane = journal.item(b.effectId()).responsibility().binding();
      assertEquals(1, journal.items(lane, 0, 10).size());
      assertEquals(first, journal.progress(lane).firstOpen().committed());

      var changed = new Target(b.target().targetId(), new Revision("4"), b.target().payloadRef(),
          b.target().payloadDigest());
      var revised = source.add(copy, source.calculation("U01", "complete-10", changed));
      journal.scan(revised);
      assertEquals(3, journal.bindings().size());
      assertEquals(1, journal.progress(lane).inFlight());

      var conflict = new Target(b.target().targetId(), b.target().bindingVersion(),
          b.target().payloadRef(), start.frameDigest());
      var invalid = source.add(revised, source.calculation("U03", "new", changed),
          source.calculation("U01", "complete-10", conflict));
      assertThrows(IllegalStateException.class, () -> journal.scan(invalid));
      assertEquals(revised, journal.scanned());
      assertEquals(invalid, journal.unresolved());
      assertThrows(IllegalStateException.class, () -> journal.scan(source.add(revised)));
      assertEquals(3, journal.bindings().stream().mapToInt(k -> journal.items(k, 0, 10).size()).sum());
    }
  }

  @Test void brokenSourceOrDeliveryPrefixCannotTakeOver() {
    try (var journal = open(1)) {
      var foreign = new Partition(first.partition().spaceId(), first.partition().runScope(),
          first.partition().version(), first.partition().stageId(), new Identity("p1"));
      assertThrows(IllegalStateException.class,
          () -> journal.scan(new Boundary(foreign, 8, 42, first.frameDigest())));
      assertThrows(IllegalStateException.class, () -> journal.scan(source.add(first)));
      journal.scan(first);
      journal.reserve(b.effectId(), payload);
    }

    assertThrows(IllegalStateException.class, () -> open(1));
    source.frames.put(first, source.frames.get(source.add(start)));
    assertThrows(IllegalArgumentException.class, () -> open(2));
    source.frames.put(first, source.frame);
    events.remove(1);
    assertEquals("DELIVERY_PREFIX_MISMATCH", assertThrows(IllegalStateException.class, () -> open(2)).getMessage());
  }
}
