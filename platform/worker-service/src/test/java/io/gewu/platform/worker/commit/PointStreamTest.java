package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PointStream.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class PointStreamTest {
  static final BusinessPointKey KEY = new BusinessPointKey(G1.spaceId(), id("G1"), id("mean"));
  static final BusinessPointKey INPUT = new BusinessPointKey(G1.spaceId(), id("P101"), id("de"));
  static final Binding BINDING = new Binding(id("mean-target"), KEY, new Revision("3"), id("publish"),
      "temperature", 15000, Set.of(INPUT));
  static final Identity READER = id("resident");
  static final class Gate implements PointStream.Access {
    boolean writable = true;
    @Override public void requireWrite(Permit permit, Binding binding) {
      if (!writable || !BINDING.equals(binding)) throw new SecurityException();
    }
    @Override public void requireRead(Permit permit, Binding binding, Identity subscriber) {
      if (!Set.of(READER, id("first"), id("restored")).contains(subscriber)) throw new SecurityException();
    }
  }

  static Instant at(long seconds) { return Instant.ofEpochSecond(seconds); }

  /** 预置输出正文，独立指定原时间和触发位置。真实算子包的正文另在 OutputBranchesIT 校验。 */
  static Step sample(long position, long offset, long seconds, String value) {
    return sample(position, offset, seconds, value, id("result-" + offset));
  }

  static Step sample(long position, long offset, long seconds, String value, Identity output) {
    var trigger = new Trigger(id("pumps"), 0, offset, id("sample"), KEY.assetId());
    var kind = value == null ? "INVALIDATED" : "VALUE";
    var event = PlanningFingerprint.of("publication-point-v1",
        List.of(output, BINDING.node(), BINDING.target(), BINDING.revision(), kind));
    var body = new TreeMap<String, Object>();
    body.put("objectId", "G1");
    body.put("nodeId", BINDING.node().value());
    body.put("outputId", output.value());
    body.put("updateId", event.value());
    body.put("kind", kind);
    body.put("eventTime", new TimestampValue(seconds, 0));
    if (value == null) {
      body.put("invalidReason", "SENSOR_OFFLINE");
      body.put("cause", INPUT);
    } else body.put("fields", Map.of("temperature", value));
    var update = new PointUpdate(BINDING.target(), id("3"), bytes(WorkerPreparationCodec.write(body)));
    return new Step(position, Kind.INPUT, trigger, bytes("source-" + offset), List.of(),
        List.of(update), List.of(), List.of());
  }

  static PartitionBatch append(PartitionJournal journal, long epoch, Step... steps) {
    var batch = journal.preparePoints(batch(epoch, journal.head(), "batch-" + journal.head().commitSeq(), steps));
    assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
    return batch;
  }

  @Test void committedBoundariesSameValuesLateAndConflict() {
    var log = new InMemoryJournal();
    try (var journal = log.open(START, VERSION, permit(1))) {
      var stream = journal.trackPoints(permit(1), List.of(BINDING), new Gate());
      assertEquals(State.MISSING, stream.initialize(KEY, READER, START, at(0)).state());
      var one = append(journal, 1, sample(20, 101, 0, "25"), sample(21, 102, 5, "30"));
      var cut = journal.head();
      var same = append(journal, 1, sample(22, 103, 9, "35"), sample(23, 104, 10, "35"));
      assertEquals(Outcome.COMMITTED, journal.submit(one).outcome());
      assertEquals("30", stream.initialize(KEY, READER, cut, at(10)).value());
      assertEquals(2, stream.initialize(KEY, READER, cut, at(10)).startAfter());
      assertEquals(3, stream.read(KEY, READER, journal.head(), 2, 1).events().get(0).position());
      assertEquals(4, stream.read(KEY, READER, journal.head(), 3, 1).events().get(0).position());
      assertThrows(IllegalArgumentException.class, () -> stream.read(KEY, READER, cut, 3, 1));
      var wrong = new Boundary(G1, cut.commitSeq(), cut.nextPosition(), START.frameDigest());
      assertThrows(IllegalStateException.class, () -> stream.initialize(KEY, READER, wrong, at(10)));
      assertThrows(SecurityException.class, () -> stream.read(KEY, id("foreign"), cut, 0, 1));

      var draft = sample(24, 105, 11, "39");
      var bad = sample(24, 104, 10, "36");
      var conflict = new Step(24, Kind.INPUT, draft.trigger(), draft.source(), List.of(), bad.points(), List.of(), List.of());
      assertThrows(IllegalArgumentException.class, () -> append(journal, 1, conflict));
      assertEquals(same.reference().result(), journal.head());
      var late = append(journal, 1, sample(24, 106, 8, "15"));
      assertTrue(late.steps().get(0).points().isEmpty());
      assertEquals("35", stream.initialize(KEY, READER, journal.head(), at(24)).value());
      assertNull(stream.initialize(KEY, READER, journal.head(), at(25)).value());
    }
  }

  @Test void explicitWithdrawalCoalescesAndDoesNotRefreshOriginalTime() {
    try (var journal = new InMemoryJournal().open(START, VERSION, permit(1))) {
      var stream = journal.trackPoints(permit(1), List.of(BINDING), new Gate());
      append(journal, 1, sample(20, 101, 2, "25"), sample(21, 102, 4, null), sample(22, 103, 5, null));
      var at = stream.initialize(KEY, READER, journal.head(), at(8));
      assertEquals(State.INVALIDATED, at.state());
      assertEquals("SENSOR_OFFLINE", at.invalidReason());
      assertEquals(INPUT, at.cause());
      assertEquals(2, at.startAfter());
      assertEquals(at(2).toString(), at.sampleTime());
      assertTrue(stream.due(at(60)).isEmpty());
      append(journal, 1, sample(23, 104, 62, "25"));
      assertEquals(State.VALID, stream.initialize(KEY, READER, journal.head(), at(62)).state());
    }
  }

  @Test void expiredTimerCannotRevokeReplacementOrRenewItself() {
    try (var journal = new InMemoryJournal().open(START, VERSION, permit(1))) {
      var stream = journal.trackPoints(permit(1), List.of(BINDING), new Gate());
      append(journal, 1, sample(20, 101, 0, "25"));
      assertTrue(stream.due(at(15).minusNanos(1)).isEmpty());
      var old = stream.due(at(15)).orElseThrow();
      append(journal, 1, sample(21, 102, 15, "25"));
      var stale = new Step(22, old.kind(), old.trigger(), old.source(), old.changes(), old.points(), List.of(), List.of());
      assertThrows(IllegalArgumentException.class, () -> append(journal, 1, stale));
      append(journal, 1, stream.due(at(30)).orElseThrow());
      assertTrue(stream.due(at(100)).isEmpty());
      assertEquals(22, journal.head().nextPosition());
      assertEquals(State.EXPIRED, stream.initialize(KEY, READER, journal.head(), at(100)).state());
      append(journal, 1, sample(22, 103, 15, "25"));
      assertEquals(3, stream.read(KEY, READER, journal.head(), 0, 10).head());
    }
  }

  @Test void lateOriginalNeedsCommittedTimerOwnDeadlineAndWriteAccess() {
    var log = new InMemoryJournal();
    var gate = new Gate();
    var input = sample(21, 102, 11, "30");
    var late = PointStream.late(input, 26000);
    try (var journal = log.open(START, VERSION, permit(1))) {
      var stream = journal.trackPoints(permit(1), List.of(BINDING), gate, 32, true);
      append(journal, 1, sample(20, 101, 10, "25"));
      assertThrows(IllegalArgumentException.class, () -> append(journal, 1, late));
      append(journal, 1, stream.due(at(25)).orElseThrow());
      assertThrows(IllegalArgumentException.class, () -> append(journal, 1, PointStream.late(input, 25999)));
      for (long invalid : List.of(9L, 10L, 25L))
        assertThrows(IllegalArgumentException.class, () -> append(journal, 1,
            PointStream.late(sample(21, 102, invalid, "30"), 40000)));
      gate.writable = false;
      assertThrows(SecurityException.class, () -> append(journal, 1, late));
      gate.writable = true;
      var batch = append(journal, 1, late);
      assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
      assertEquals(2, stream.initialize(KEY, READER, journal.head(), at(26)).startAfter());
      assertTrue(stream.due(at(100)).isEmpty());
    }
    try (var journal = log.open(START, VERSION, permit(2))) {
      var stream = journal.trackPoints(permit(2), List.of(BINDING), gate, 32, true);
      assertEquals(State.EXPIRED, stream.initialize(KEY, READER, journal.head(), at(26)).state());
      var conflict = assertThrows(IllegalArgumentException.class,
          () -> append(journal, 2, sample(22, 102, 11, "31")));
      assertEquals("POINT_EVENT_CONFLICT", conflict.getMessage());
      append(journal, 2, sample(22, 103, 27, "32"));
      assertEquals("32", stream.initialize(KEY, READER, journal.head(), at(28)).value());
      assertEquals(3, stream.read(KEY, READER, journal.head(), 0, 10).head());
    }
  }

  @Test void revokedWriteAndLostReceiptNeverExposeAnUnconfirmedCandidate() {
    var log = new InMemoryJournal();
    var gate = new Gate();
    PartitionBatch batch;
    try (var journal = log.open(START, VERSION, permit(1))) {
      var stream = journal.trackPoints(permit(1), List.of(BINDING), gate);
      var draft = batch(1, START, "one", sample(20, 101, 0, "25"));
      assertThrows(IllegalArgumentException.class, () -> journal.submit(draft));
      batch = journal.preparePoints(draft);
      gate.writable = false;
      assertThrows(SecurityException.class, () -> journal.submit(batch));
      gate.writable = true;
      log.after = ignored -> { throw new IllegalStateException("lost"); };
      assertThrows(PartitionJournal.Uncertain.class, () -> journal.submit(batch));
      assertThrows(IllegalStateException.class, () -> stream.initialize(KEY, READER, START, at(1)));
    }
    try (var next = log.open(START, VERSION, permit(2))) {
      assertEquals(Outcome.COMMITTED, next.lookup(batch.reference()).outcome());
      var stream = next.trackPoints(permit(2), List.of(BINDING), gate);
      assertEquals(1, stream.read(KEY, READER, next.head(), 0, 10).head());
    }
  }

  @Test void sharedIngressReplacementCancelsQueuedExpiryWithoutConsumingAnotherInput() throws Exception {
    var ref = new DataStreamContract.StreamRef(G1.spaceId(), id("source"), id("temp"), new Revision("1"), new Revision("1"));
    var field = new DataStreamContract.PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "C");
    var source = new SharedIngress.Key(new DataStreamContract(1, ref, List.of(field)), START.frameDigest(), id("live"));
    var intake = new Partition(G1.spaceId(), G1.runScope(), G1.version(), id("read"), id("p0"));
    var plan = new SharedIngress.Subscription(source, intake, Map.of(0, 0L), G1.stageId(),
        Map.of(id("D1"), List.of(KEY.assetId())));
    var owner = new Permit(intake, 1, id("intake"));
    Routing route = (s, r, v, stage, group) -> G1.partitionId();
    var start = new Boundary(G1, 0, 0, START.frameDigest());
    var cap = new Capacity(8, 50000);
    var limits = new Limits(1, 1, 1, 1, cap, cap, cap, Duration.ofSeconds(1), true);
    var release = new CountDownLatch(1);
    try (var ingress = new InMemoryJournal().open(plan.start(), IngressRun.VERSION, owner);
         var journal = new InMemoryJournal().open(start, VERSION, permit(1));
         var pool = new PartitionScheduler<Integer>(limits, route)) {
      var run = new IngressRun(plan, route, (s, p) -> {}, owner, ingress);
      var target = new IngressTarget(run, permit(1), journal);
      var stream = journal.trackPoints(permit(1), List.of(BINDING), new Gate());
      var entered = new CountDownLatch(1);
      pool.register(permit(1), start, VERSION, 0, new Quota(1, 1, 1), (n, event) -> {
        if (n == 1) {
          entered.countDown();
          try {
            assertTrue(release.await(15, TimeUnit.SECONDS));
          } catch (InterruptedException error) {
            throw new AssertionError(error);
          }
        }
        var output = sample(n, event.trigger().offset(), n * 15L, "25");
        return new Candidate<>(n + 1, new Step(n, event.kind(), event.trigger(), event.source(),
            List.of(), output.points(), List.of(), List.of()));
      }, run::requireAccepted, journal);
      for (int i = 0; i < 2; i++) {
        var raw = "{\"deviceId\":\"D1\",\"timestamp\":100,\"properties\":{\"de\":25}}";
        SharedSample.commitAndReplay(run, 0, i, raw);
        assertEquals(Admission.ACCEPTED, target.offer(pool).orElseThrow());
        if (i == 0) await().until(() -> pool.status(permit(1)).phase() == Phase.IDLE);
      }
      assertTrue(entered.await(15, TimeUnit.SECONDS));
      assertEquals(Admission.ACCEPTED, pool.expirePoints(permit(1), at(15)).orElseThrow());
      assertTrue(pool.expirePoints(permit(1), at(15)).isEmpty());
      release.countDown();
      await().until(() -> pool.status(permit(1)).phase() == Phase.IDLE);
      assertEquals(2, target.reconcile().commitSeq());
      assertEquals(State.VALID, stream.initialize(KEY, READER, journal.head(), at(15)).state());
      assertEquals(Admission.ACCEPTED, pool.expirePoints(permit(1), at(30)).orElseThrow());
      await().until(() -> pool.status(permit(1)).phase() == Phase.IDLE);
      assertEquals(2, target.reconcile().nextPosition());
      assertEquals(3, target.reconcile().commitSeq());
      assertEquals(State.EXPIRED, stream.initialize(KEY, READER, journal.head(), at(30)).state());
    } finally {
      release.countDown();
    }
  }
}
