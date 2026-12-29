package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PointStream.Binding;
import io.gewu.platform.worker.commit.PointSubscription.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointSubscriptionTest {
  static final Instant ZERO = Instant.parse("2026-12-22T02:00:00Z");
  static final Identity SPACE = id("plant-a");
  static final Binding DP = binding(101);
  static final Permit U = owner("U", 1);
  static final Permit D1 = owner("D1", 1);
  static final Permit D2 = owner("D2", 1);
  static final Permit FIRST = owner("first", 1);

  static Permit owner(String run, long epoch) {
    var stage = run.equals("U") ? "publish" : "subscribe";
    var partition = new Partition(SPACE, id(run), id("V7"), id(stage), id("p0"));
    return new Permit(partition, epoch, id(run + "-" + epoch));
  }

  static Boundary zero(Permit owner) {
    return new Boundary(owner.partition(), 0, 0, START.frameDigest());
  }

  static Binding binding(int pump) {
    var asset = "P%03d".formatted(pump);
    var key = new BusinessPointKey(SPACE, id(asset), id(asset + ".dp"));
    return new Binding(id("point"), key, new Revision("3"), id("output"), "dp", 15000, Set.of());
  }

  static Route route(Binding binding) {
    return new Route(U.partition(), binding.point(), binding.revision(), id("aggregate"), id("g0"));
  }

  static final class Gate implements PointStream.Access {
    boolean allowed = true;
    @Override public void requireWrite(Permit owner, Binding binding) {
      assertEquals(U.partition(), owner.partition());
    }
    @Override public void requireRead(Permit owner, Binding binding, Identity subscriber) {
      if (!allowed || !Set.of("D1", "D2", "first").contains(subscriber.value())) throw new SecurityException();
    }
  }

  static Step publish(Binding binding, long position, long offset, long seconds, String value, String output) {
    var asset = binding.point().assetId();
    var trigger = new Trigger(id("pumps"), 0, offset, asset, asset);
    var update = PlanningFingerprint.of("publication-point-v1",
        List.of(id(output), binding.node(), binding.target(), binding.revision(), "VALUE"));
    var body = new TreeMap<String, Object>();
    body.put("objectId", asset.value());
    body.put("nodeId", binding.node().value());
    body.put("outputId", output);
    body.put("updateId", update.value());
    body.put("kind", "VALUE");
    body.put("eventTime", new TimestampValue(ZERO.plusSeconds(seconds).getEpochSecond(), 0));
    body.put("fields", Map.of("dp", value));
    var point = new PointUpdate(binding.target(), id("3"), bytes(WorkerPreparationCodec.write(body)));
    return new Step(position, Kind.INPUT, trigger, bytes(output), List.of(), List.of(point), List.of(), List.of());
  }

  static void submit(PartitionJournal journal, Permit owner, Step... steps) {
    var batch = new PartitionBatch(owner, journal.head(), id("batch-" + journal.head().commitSeq()), VERSION, List.of(steps));
    assertEquals(Outcome.COMMITTED, journal.submit(journal.preparePoints(batch)).outcome());
  }

  static List<PointEvent> outputs(PartitionJournal journal) {
    var result = new ArrayList<PointEvent>();
    var ids = new HashSet<Identity>();
    for (long n = 1; n <= journal.head().commitSeq(); n++) {
      for (var step : journal.committed(n).steps()) {
        if (step.kind() == Kind.TIMER) {
          assertTrue(step.downstream().isEmpty());
          continue;
        }
        assertEquals(1, step.downstream().size());
        var message = step.downstream().get(0);
        assertTrue(ids.add(message.messageId()));
        assertEquals(step.source(), message.payload());
        result.add(WorkerPreparationCodec.read(PartitionUpdate.decode(message.payload()), PointEvent.class));
      }
    }
    return result;
  }

  private final InMemoryJournal log = new InMemoryJournal();
  private final PartitionJournal producer = new InMemoryJournal().open(zero(U), VERSION, U);
  private final PartitionJournal consumer = log.open(zero(D2), VERSION, D2);
  private final Gate gate = new Gate();
  private final List<PartitionBatch> retained = new ArrayList<>();
  private final PointSubscription reader = new PointSubscription(consumer, D2, route(DP), retained::add);

  private PointStream stream(int keep) {
    return producer.trackPoints(U, List.of(DP), gate, keep);
  }

  private void send(int n) {
    submit(producer, U, publish(DP, n - 1, n, n, "0.75", "value-" + n));
  }

  @Test void refreshedPointExpiresOnceWithoutNewInputAndResumesAtTheConfirmedEvent() {
    var stream = stream(8);
    reader.start(stream, ZERO);
    send(1);
    send(2);
    assertEquals(2, reader.poll(stream, 8).confirmed());
    assertTrue(producer.duePoint(ZERO.plusSeconds(16)).isEmpty());
    var cut = reader.progress().orElseThrow();
    assertEquals(PointStream.State.VALID, stream.initialize(DP.point(), id("D2"), cut.at(),
        ZERO.plusSeconds(17).minusNanos(1)).state());
    assertEquals(PointStream.State.EXPIRED, stream.initialize(DP.point(), id("D2"), cut.at(),
        ZERO.plusSeconds(17)).state());
    assertEquals(2, reader.poll(stream, 8).confirmed());

    submit(producer, U, producer.duePoint(ZERO.plusSeconds(17)).orElseThrow());
    assertEquals(Kind.TIMER, producer.committed(3).steps().get(0).kind());
    assertEquals(3, reader.poll(stream, 8).confirmed());
    var expiry = outputs(consumer).get(2);
    assertNull(expiry.value());
    assertEquals("EXPIRED", expiry.invalidReason());
    assertEquals(ZERO.plusSeconds(2), Instant.parse(expiry.sampleTime()));
    assertEquals(ZERO.plusSeconds(17), Instant.parse(expiry.effectiveAt()));
    assertTrue(producer.duePoint(ZERO.plusSeconds(90)).isEmpty());

    var next = owner("D2", 2);
    try (var recovered = log.open(zero(D2), VERSION, next)) {
      var again = new PointSubscription(recovered, next, route(DP), retained::add);
      assertEquals(3, again.resume(stream).confirmed());
      assertEquals(3, again.poll(stream, 8).confirmed());
      assertEquals(3, outputs(recovered).size());
    }
  }

  @Test void onlyCommittedAttemptsAdvanceAndLostReplyIsQueriedBeforeTakeover() {
    var source = stream(4);
    reader.start(source, ZERO);
    send(1);
    log.after = batch -> { throw new IllegalStateException("reply lost"); };
    var unknown = assertThrows(PartitionJournal.Uncertain.class, () -> reader.poll(source, 1));
    assertEquals(retained.get(1).reference(), unknown.attempt());
    assertEquals(Outcome.UNKNOWN, consumer.lookup(unknown.attempt()).outcome());
    assertThrows(IllegalStateException.class, () -> reader.poll(source, 1));
    log.after = batch -> {};
    send(2);

    var next = owner("D2", 2);
    try (var recovered = log.open(zero(D2), VERSION, next)) {
      assertEquals(Outcome.COMMITTED, recovered.lookup(unknown.attempt()).outcome());
      var subscription = new PointSubscription(recovered, next, route(DP), retained::add);
      assertThrows(IllegalStateException.class, () -> subscription.start(source, ZERO.plusSeconds(2)));
      assertThrows(IllegalStateException.class, () -> subscription.poll(source, 1));
      assertEquals(1, subscription.resume(source).resumeAfter());
      assertEquals(2, subscription.poll(source, 1).confirmed());
      assertEquals(List.of(1L, 2L), outputs(recovered).stream().map(PointEvent::position).toList());
    }
  }

  @Test void revokedBetweenSendAndCommitDoesNotAcknowledge() {
    var source = stream(2);
    reader.start(source, ZERO);
    send(1);
    log.before = batch -> gate.allowed = false;
    var failure = assertThrows(PartitionJournal.Uncertain.class, () -> reader.poll(source, 1));
    assertInstanceOf(SecurityException.class, failure.getCause());
    var next = owner("D2", 2);
    try (var recovered = log.open(zero(D2), VERSION, next)) {
      assertEquals(Outcome.NOT_COMMITTED, recovered.lookup(failure.attempt()).outcome());
      var subscription = new PointSubscription(recovered, next, route(DP), retained::add);
      assertEquals(0, subscription.progress().orElseThrow().confirmed());
      assertThrows(SecurityException.class, () -> subscription.resume(source));
      assertTrue(outputs(recovered).isEmpty());
    }
  }

  @Test void frozenPageDoesNotSkipNewInputsAndExpiredValueIsWithdrawnOnce() {
    var source = stream(3);
    assertThrows(IllegalStateException.class, () -> reader.resume(source));
    reader.start(source, ZERO);
    send(1);
    send(2);
    assertEquals(1, reader.poll(source, 1).confirmed());
    send(3);
    assertEquals(2, reader.poll(source, 10).confirmed());
    assertEquals(3, reader.poll(source, 10).confirmed());
    submit(producer, U, source.due(ZERO.plusSeconds(18)).orElseThrow());
    assertEquals(4, reader.poll(source, 10).confirmed());
    assertEquals("EXPIRED", outputs(consumer).get(3).invalidReason());
    assertTrue(source.due(ZERO.plusSeconds(20)).isEmpty());
    var head = consumer.head();
    reader.poll(source, 10);
    assertEquals(head, consumer.head());
    var changed = new Route(U.partition(), DP.point(), new Revision("4"), id("aggregate"), id("g0"));
    var wrong = new PointSubscription(consumer, D2, changed, retained::add);
    assertThrows(IllegalStateException.class, wrong::progress);
    assertThrows(IllegalArgumentException.class, () -> consumer.submit(new PartitionBatch(
        D2, head, id("fake"), VERSION, retained.get(0).steps().stream().map(s -> new Step(head.nextPosition(),
            s.kind(), s.trigger(), s.source(), s.changes(), s.points(), s.downstream(), s.deliveries())).toList())));
  }

  @Test void retentionAppliesToOldPagesButNotToCurrentInitialState() {
    var source = stream(2);
    reader.start(source, ZERO);
    send(1);
    send(2);
    var cut = producer.head();
    send(3);
    assertThrows(Gap.class, () -> source.read(DP.point(), id("D2"), cut, 0, 1));
    var failure = assertThrows(Gap.class, () -> reader.poll(source, 10));
    assertEquals(1, failure.from);
    assertEquals(1, failure.through);
    assertEquals(0, reader.progress().orElseThrow().confirmed());
    assertThrows(IllegalStateException.class, () -> reader.poll(source, 10));
    assertEquals(1, source.read(DP.point(), id("D2"), cut, 1, 10).events().size());
    try (var fresh = new InMemoryJournal().open(zero(FIRST), VERSION, FIRST)) {
      var other = new PointSubscription(fresh, FIRST, route(DP), retained::add);
      assertEquals(3, other.start(source, ZERO.plusSeconds(4)).confirmed());
      assertTrue(outputs(fresh).isEmpty());
    }
  }

  @Test void largePayloadsSplitWithoutAcknowledgingTheUnreadSuffix() {
    var source = stream(160);
    reader.start(source, ZERO);
    var steps = java.util.stream.IntStream.range(0, 160)
        .mapToObj(i -> publish(DP, i, i, i, "泵".repeat(1000), "value-" + i)).toArray(Step[]::new);
    for (int i = 0; i < steps.length; i += 20) submit(producer, U, Arrays.copyOfRange(steps, i, i + 20));

    var first = reader.poll(source, 1000);
    assertTrue(first.confirmed() > 0 && first.confirmed() < first.head());
    for (int n = 0; n < 10 && reader.progress().orElseThrow().confirmed() < 160; n++) reader.poll(source, 1000);
    assertEquals(160, outputs(consumer).size());
    for (var batch : retained)
      assertTrue(WorkerPreparationCodec.write(batch).getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 1_000_000);
  }
}
