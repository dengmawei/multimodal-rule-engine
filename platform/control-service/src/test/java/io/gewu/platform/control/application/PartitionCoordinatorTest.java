package io.gewu.platform.control.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.ResultDelivery.Receipt;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PartitionCoordinatorTest {
  private final Identity a = new Identity("a");
  private final Identity b = new Identity("b");
  private final Partition partition = new Partition(a, b, a, b, a);
  private final byte[] bytes = "original".getBytes(UTF_8);
  private final String encoded = PartitionUpdate.encode(bytes);
  private final Boundary start = new Boundary(partition, 0, 20, PackageDigest.ofBytes(bytes));
  private final Input input = new Input(20, 21, new ResultDelivery.Trigger(a, 0, 700, b, a),
      PackageDigest.ofBytes(bytes));
  private final PartitionUpdate update = new PartitionUpdate(input, encoded, encoded, List.of());
  private final List<Entry> history = new ArrayList<>();
  private boolean allowed = true;
  private Runnable afterSend = () -> {};
  private Runnable afterCommit = () -> {};
  private final Journal journal = new Journal() {
    public void recover(Consumer<Entry> reader) { history.forEach(reader); }
    public void append(Entry entry, Runnable check) {
      afterSend.run();
      check.run();
      history.add(entry);
      afterCommit.run();
    }
    public void close() {}
  };
  private final Access access = new Access() {
    public boolean canRead(Identity worker, Partition key) { return partition.equals(key); }
    public boolean canWrite(Identity worker, Permit permit) { return allowed; }
    public Input accepted(Boundary head) { return acceptedInput; }
  };
  private Input acceptedInput = input;
  private final PartitionCoordinator control = new PartitionCoordinator(start, access, journal);
  private final Permit permit = control.assign(0, start, a).permit();
  private final Candidate first = update.prepare(permit, start);

  @Test void legacyGrantAndFrameWithoutDeliveryFieldStillRecover() {
    control.submit(a, first);
    history.replaceAll(entry -> {
      var old = WorkerPreparationCodec.write(entry).replace(",\"delivery\":null", "");
      assertFalse(old.contains("\"delivery\""));
      return WorkerPreparationCodec.read(old.getBytes(UTF_8), Entry.class);
    });
    var recovered = new PartitionCoordinator(start, access, journal);
    assertEquals(first, recovered.committed(1));
    assertEquals(control.owner(), recovered.owner());
  }

  private class Endpoint implements Sink {
    Target target = new Target(a, new Revision("7"));
    PackageDigest endpoint = input.inputDigest();
    List<Attempt> puts = new ArrayList<>();
    List<Attempt> queries = new ArrayList<>();
    Finding finding = Finding.APPLIED;
    Runnable duringPut = () -> {};

    public Target target() { return target; }
    public PackageDigest endpoint() { return endpoint; }
    public Reply put(Attempt attempt, byte[] body) {
      assertArrayEquals(bytes, body);
      assertEquals(attempt, control.delivery(attempt.effectId()).progress().attempt());
      puts.add(attempt);
      duringPut.run();
      return reply(attempt);
    }
    public Reply query(Attempt attempt) {
      queries.add(attempt);
      return reply(attempt);
    }
    private Reply reply(Attempt attempt) {
      return new Reply(finding, finding == Finding.APPLIED
          ? new Receipt(target, attempt.effectId(), attempt.payloadDigest(), b) : null);
    }
  }

  private ResultDelivery commit(Endpoint... endpoints) {
    var result = new ResultDelivery.Result(a, b, a, input.trigger(), b, 0);
    var outputs = Arrays.stream(endpoints).map(sink -> new PartitionUpdate.Output(
        new ResultDelivery(result, sink.target, input.inputDigest()), encoded)).toList();
    control.submit(a, new PartitionUpdate(input, encoded, encoded, outputs).prepare(permit, start));
    return outputs.get(0).delivery();
  }

  private void queued(int count, Endpoint... targets) {
    var outputs = new ArrayList<PartitionUpdate.Output>();
    for (int i = 0; i < count; i++) {
      var result = new ResultDelivery.Result(a, b, a, input.trigger(), b, i);
      for (var sink : targets) {
        outputs.add(new PartitionUpdate.Output(new ResultDelivery(result, sink.target, input.inputDigest()), encoded));
      }
    }
    control.submit(a, new PartitionUpdate(input, encoded, encoded, outputs).prepare(permit, start));
  }

  @Test void boundedDrainRechecksAuthorizationBeforeEveryAttempt() {
    var sink = new Endpoint();
    queued(4, sink);
    var pump = new PointDelivery(System::nanoTime, 2, 1);
    var checks = new ArrayList<Integer>();
    Runnable verify = () -> {
      checks.add(sink.puts.size());
      if (checks.size() == 4) throw new SecurityException();
    };
    var key = new PointDelivery.Key("g", a);
    var sinks = Map.<Target, Sink>of(sink.target, sink);
    pump.drain(key, List.of(control), sinks, 2, verify, () -> {});
    assertEquals(2, control.observe().outstanding());
    assertThrows(SecurityException.class, () -> pump.drain(key, List.of(control), sinks, 2, verify, () -> {}));
    assertEquals(List.of(0, 1, 2, 3), checks);
    assertEquals(3, sink.puts.size());
    assertEquals(1, control.observe().outstanding());
    assertEquals(State.PENDING, control.observe().deliveries().get(0).progress().state());
  }

  @Test void unknownWaitsForOriginalLookupWhileOtherTargetDrainsInOrder() {
    var delayed = new Endpoint();
    var other = new Endpoint();
    other.target = new Target(b, new Revision("7"));
    delayed.finding = Finding.UNKNOWN;
    queued(3, delayed, other);
    var time = new java.util.concurrent.atomic.AtomicLong();
    var pump = new PointDelivery(time::get, 2, 1);
    var targets = List.of(delayed.target, other.target);
    var sinks = Map.<Target, Sink>of(delayed.target, delayed, other.target, other);
    other.duringPut = () -> assertEquals(1, delayed.puts.size());
    Runnable drain = () -> targets.forEach(target -> pump.drain(
        new PointDelivery.Key("g", target.targetId()), List.of(control), sinks, 16, () -> {}, () -> {}));
    drain.run();
    assertEquals(3, other.puts.size());
    assertEquals(3, control.observe().outstanding());
    time.set(999_999_999L);
    drain.run();
    assertTrue(delayed.queries.isEmpty());
    time.incrementAndGet();
    drain.run();
    drain.run();
    assertEquals(delayed.puts, delayed.queries);
    assertEquals(1, delayed.puts.size());
    delayed.finding = Finding.APPLIED;
    time.addAndGet(1_000_000_000L);
    drain.run();
    assertEquals(List.of(delayed.puts.get(0), delayed.puts.get(0)), delayed.queries);
    System.out.println("unknown PUT " + delayed.puts + " GET at 1s, 2s " + delayed.queries);
    assertEquals(3, delayed.puts.size());
    assertEquals(0, control.observe().outstanding());
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS), "delivery did not progress");
    } catch (InterruptedException interrupted) {
      throw new AssertionError(interrupted);
    }
  }

  @Test void blockedPutIsExclusiveAcrossScansWhileAnotherTargetFinishes() {
    var slow = new Endpoint();
    var fast = new Endpoint();
    fast.target = new Target(b, new Revision("7"));
    slow.finding = Finding.UNKNOWN;
    queued(3, slow, fast);
    var sinks = Map.<Target, Sink>of(slow.target, slow, fast.target, fast);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var completed = new CountDownLatch(1);
    var returned = new CountDownLatch(1);
    slow.duringPut = () -> {
      entered.countDown();
      await(release);
    };
    var slowKey = new PointDelivery.Key("g", a);
    var fastKey = new PointDelivery.Key("g", b);
    var duplicate = new java.util.concurrent.atomic.AtomicBoolean();
    try (var pump = new PointDelivery(System::nanoTime, 2, 1)) {
      var slowWork = new PointDelivery.Work(slowKey, () -> {
        pump.drain(slowKey, List.of(control), sinks, 3, () -> {}, () -> {});
        returned.countDown();
      });
      var fastWork = new PointDelivery.Work(fastKey, () -> {
        pump.drain(fastKey, List.of(control), sinks, 3, () -> {}, () -> {});
        completed.countDown();
      });
      pump.schedule(List.of(slowWork));
      await(entered);
      try {
        pump.schedule(List.of(new PointDelivery.Work(slowKey, () -> duplicate.set(true)), fastWork));
        await(completed);
        assertFalse(duplicate.get());
        assertEquals(1, slow.puts.size());
        assertTrue(slow.queries.isEmpty());
        assertEquals(State.UNKNOWN, control.pending(a).progress().state());
        assertEquals(3, control.outstanding(a));
        assertNull(control.pending(b));
        var expected = control.committed(1).update().outputs().stream()
            .map(PartitionUpdate.Output::delivery).filter(d -> d.target().equals(fast.target))
            .map(ResultDelivery::effectId).toList();
        assertEquals(expected, fast.puts.stream().map(Attempt::effectId).toList());
        System.out.println("blocked PUT " + slow.puts + " concurrent PUT " + fast.puts);
      } finally {
        release.countDown();
      }
      await(returned);
    }
  }

  @Test void fullQueueResumesAtFirstRejectedKeyWithoutCallerExecution() {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var second = new CountDownLatch(1);
    var finishSecond = new CountDownLatch(1);
    var third = new CountDownLatch(1);
    var order = new CopyOnWriteArrayList<Integer>();
    try (var pump = new PointDelivery(System::nanoTime, 1, 1)) {
      var first = new PointDelivery.Work(new PointDelivery.Key("first", a), () -> {
        order.add(1);
        entered.countDown();
        await(release);
      });
      var next = new PointDelivery.Work(new PointDelivery.Key("next", a), () -> {
        order.add(2);
        second.countDown();
        await(finishSecond);
      });
      var last = new PointDelivery.Work(new PointDelivery.Key("last", a), () -> {
        order.add(3);
        third.countDown();
      });
      pump.schedule(List.of(first));
      await(entered);
      try {
        pump.schedule(List.of(first, next, next, last));
        assertEquals(List.of(1), order);
      } finally {
        release.countDown();
      }
      await(second);
      try {
        // 第一个键又有工作，最后一个键必须优先拿到唯一的队列位置。
        pump.schedule(List.of(first, last));
      } finally {
        finishSecond.countDown();
      }
      await(third);
      assertEquals(List.of(1, 2, 3), order);
    }
  }

  @Test void revisionLostAfterReservationPreventsSendingAndRecoveryOnlyQueries() {
    var sink = new Endpoint();
    var effect = commit(sink).effectId();
    var original = control.owner();
    assertThrows(IllegalStateException.class, () -> control.deliverNext(original, sink, () -> {
      control.assign(1, control.head(), b);
      throw new IllegalStateException("PARTITION_FENCED");
    }));
    assertTrue(sink.puts.isEmpty());
    var attempt = control.delivery(effect).progress().attempt();
    sink.finding = Finding.UNKNOWN;
    control.deliverNext(control.owner(), sink);
    assertEquals(List.of(attempt), sink.queries);
    assertTrue(sink.puts.isEmpty());
    System.out.println("fenced PUT " + sink.puts + " recovery GET " + sink.queries);
  }

  @Test void takeoverRejectsLateReceiptAndQueriesOnlyOriginalBinding() {
    var sink = new Endpoint();
    var sender = control.owner();
    assertTrue(control.deliverNext(sender, sink).isEmpty());
    var effect = commit(sink).effectId();
    sink.duringPut = () -> {
      assertEquals(State.UNKNOWN, control.deliverNext(sender, sink).orElseThrow().progress().state());
      control.assign(1, control.head(), b);
    };
    assertThrows(IllegalStateException.class, () -> control.deliverNext(sender, sink));
    assertThrows(IllegalStateException.class, () -> control.deliverNext(sender, sink));
    var recovered = new PartitionCoordinator(start, access, journal);
    var wrong = new Endpoint();
    wrong.target = new Target(a, new Revision("8"));
    assertThrows(IllegalStateException.class, () -> recovered.deliverNext(recovered.owner(), wrong));
    wrong.target = sink.target;
    wrong.endpoint = PackageDigest.ofBytes(new byte[0]);
    assertThrows(IllegalStateException.class, () -> recovered.deliverNext(recovered.owner(), wrong));
    assertTrue(wrong.queries.isEmpty());
    assertTrue(wrong.puts.isEmpty());
    assertEquals(State.UNKNOWN, recovered.delivery(effect).progress().state());
    assertEquals(State.ACKNOWLEDGED, recovered.deliverNext(recovered.owner(), sink).orElseThrow().progress().state());
    assertEquals(1, sink.puts.size());
    assertEquals(sink.puts, sink.queries);
  }

  @Test void lostReservationReplyForbidsPutEvenAfterReopening() {
    var sink = new Endpoint();
    var effect = commit(sink).effectId();
    afterCommit = () -> { throw new IllegalStateException("lost"); };
    assertThrows(IllegalStateException.class, () -> control.deliverNext(control.owner(), sink));
    assertThrows(IllegalStateException.class, () -> control.delivery(effect));
    var recovered = new PartitionCoordinator(start, access, journal);
    sink.finding = Finding.UNKNOWN;
    var unresolved = recovered.deliverNext(recovered.owner(), sink).orElseThrow();
    assertEquals(State.UNKNOWN, unresolved.progress().state());
    assertEquals(List.of(unresolved.progress().attempt()), sink.queries);
    assertTrue(sink.puts.isEmpty());
  }

  @Test void lostAcknowledgmentReplyRecoversWithoutNetwork() {
    var sink = new Endpoint();
    var effect = commit(sink).effectId();
    sink.duringPut = () -> afterCommit = () -> { throw new IllegalStateException("lost"); };
    assertThrows(IllegalStateException.class, () -> control.deliverNext(control.owner(), sink));
    var recovered = new PartitionCoordinator(start, access, journal);
    assertEquals(b, recovered.delivery(effect).progress().receiptId());
    assertTrue(recovered.deliverNext(recovered.owner(), sink).isEmpty());
    assertEquals(1, sink.puts.size());
    assertTrue(sink.queries.isEmpty());
  }

  @Test void refusalPausesOneTargetWithoutBlockingAnother() {
    var refused = new Endpoint();
    refused.finding = Finding.REJECTED;
    var other = new Endpoint();
    other.target = new Target(b, new Revision("7"));
    commit(refused, other);
    var held = control.deliverNext(control.owner(), refused).orElseThrow();
    assertEquals(Hold.REJECTED, held.hold());
    assertEquals(State.ACKNOWLEDGED, control.deliverNext(control.owner(), other).orElseThrow().progress().state());
    var recovered = new PartitionCoordinator(start, access, journal);
    assertEquals(held, recovered.deliverNext(recovered.owner(), refused).orElseThrow());
    assertTrue(refused.queries.isEmpty());
    assertEquals(1, refused.puts.size());
  }

  @Test void repeatedEffectRetainsFirstProgressAndBindingAcrossFrames() {
    var sink = new Endpoint();
    var firstDelivery = commit(sink);
    var original = control.deliverNext(control.owner(), sink).orElseThrow();
    acceptedInput = new Input(21, 22, input.trigger(), input.inputDigest());
    var changed = new ResultDelivery(firstDelivery.result(), sink.target, PackageDigest.ofBytes(new byte[0]));
    var conflicting = new PartitionUpdate(acceptedInput, encoded, encoded,
        List.of(new PartitionUpdate.Output(changed, "")));
    assertThrows(IllegalArgumentException.class, () -> control.submit(a, conflicting.prepare(permit, control.head())));

    var second = new ResultDelivery(new ResultDelivery.Result(a, b, a, input.trigger(), b, 1),
        sink.target, input.inputDigest());
    var outputs = List.of(new PartitionUpdate.Output(firstDelivery, encoded),
        new PartitionUpdate.Output(second, encoded));
    control.submit(a, new PartitionUpdate(acceptedInput, encoded, encoded, outputs).prepare(permit, control.head()));
    assertEquals(original, control.delivery(firstDelivery.effectId()));
    var rebound = new Endpoint();
    rebound.endpoint = PackageDigest.ofBytes(new byte[0]);
    assertThrows(IllegalStateException.class, () -> control.deliverNext(control.owner(), rebound));
    assertEquals(second, control.deliverNext(control.owner(), sink).orElseThrow().progress().delivery());
    assertEquals(2, sink.puts.size());
  }

  @Test void conflictSurvivesReplayAndCorruptedAttemptCannotBeInstalled() {
    var sink = new Endpoint();
    sink.finding = Finding.CONFLICT;
    commit(sink);
    assertEquals(Hold.CONFLICT, control.deliverNext(control.owner(), sink).orElseThrow().hold());
    var recovered = new PartitionCoordinator(start, access, journal);
    assertEquals(Hold.CONFLICT, recovered.deliverNext(recovered.owner(), sink).orElseThrow().hold());
    assertTrue(sink.queries.isEmpty());
    var change = history.get(2).delivery();
    var attempt = change.attempt();
    var invalid = new Attempt(attempt.target(), attempt.effectId(), attempt.payloadDigest(), 2);
    history.set(2, new Entry(null, null, new Change(permit, invalid, change.endpoint(), null)));
    assertThrows(IllegalArgumentException.class, () -> new PartitionCoordinator(start, access, journal));
  }

  @Test void missingCommittedSequenceReportsTheAffectedPartitionAndStopsOpening() {
    control.submit(a, first);
    var second = new PartitionUpdate(new Input(21, 22, input.trigger(), input.inputDigest()),
        encoded, encoded, List.of()).prepare(permit, control.head());
    history.set(1, new Entry(null, second));
    var failure = assertThrows(IllegalStateException.class, () -> new PartitionCoordinator(start, access, journal));
    assertTrue(failure.getMessage().contains("PARTITION_REPLAY_GAP"), failure.getMessage());
    assertTrue(failure.getMessage().contains(partition.toString()));
    assertTrue(failure.getMessage().contains("[1,1]"));
  }

  @Test void revokeDuringTransactionStopsWritesAndRequiresRecovery() {
    afterSend = () -> allowed = false;
    assertThrows(SecurityException.class, () -> control.submit(a, first));
    assertEquals(1, history.size());
    assertEquals(Outcome.UNKNOWN, control.lookup(a, first.frame()).outcome());
    assertThrows(IllegalStateException.class, () -> control.assign(1, start, b));
    assertThrows(IllegalStateException.class, () -> control.committed(1));

    var recovered = new PartitionCoordinator(start, access, journal);
    assertThrows(SecurityException.class, () -> recovered.submit(a, first));
    assertEquals(start, recovered.head());
  }

  @Test void verifyAcceptedRangePermitAndFullPredecessorBeforeWriting() {
    var fork = new Boundary(partition, 0, 20, PackageDigest.ofBytes(new byte[0]));
    var other = new Permit(partition, permit.ownerEpoch(), b);
    var skip = new Input(20, 22, input.trigger(), input.inputDigest());
    var wrong = new PartitionUpdate(skip, encoded, encoded, List.of());
    for (var candidate : List.of(update.prepare(permit, fork), update.prepare(other, start), wrong.prepare(permit, start))) {
      assertThrows(IllegalStateException.class, () -> control.submit(a, candidate));
    }
    assertThrows(SecurityException.class, () -> control.lookup(b, first.frame()));
    assertEquals(1, history.size());
    assertEquals(control.submit(a, first), control.submit(a, first));
    assertEquals(2, history.size());
    assertThrows(IllegalStateException.class, () -> control.assign(1, start, b));

    control.assign(1, control.head(), b);
    assertEquals(Outcome.COMMITTED, control.lookup(a, first.frame()).outcome());
    assertThrows(IllegalStateException.class, () -> control.submit(a, first));
    assertEquals(3, history.size());
  }

  @Test void materialCorruptionOrMissingGrantPreventsRecovery() {
    var changed = PartitionUpdate.encode("changed".getBytes(UTF_8));
    assertThrows(IllegalArgumentException.class, () -> new PartitionUpdate(input, changed, encoded, List.of()));
    var altered = new PartitionUpdate(input, encoded, changed, List.of());
    assertThrows(IllegalArgumentException.class, () -> new Candidate(first.frame(), altered));
    var delivery = new ResultDelivery(new ResultDelivery.Result(a, b, a, input.trigger(), b, 0),
        new ResultDelivery.Target(b, new Revision("1")), input.inputDigest());
    assertThrows(IllegalArgumentException.class, () -> new PartitionUpdate.Output(delivery, changed));

    control.submit(a, first);
    history.remove(0);
    assertThrows(IllegalStateException.class, () -> new PartitionCoordinator(start, access, journal));
  }

  @Test void confirmationRequiresExactPrefixLiveHolderAndUnchangedHead() {
    var original = control.history(a, permit);
    assertEquals(new Confirmation(start, start), original.confirm(start));
    control.submit(a, first);
    assertThrows(IllegalStateException.class, () -> original.resume(start));
    var view = control.history(a, permit);
    var head = control.head();
    assertEquals(new Confirmation(start, head), view.confirm(start));
    assertEquals(first, view.committed(1));
    assertThrows(IllegalStateException.class, () -> view.confirm(new Boundary(partition, 1, 21, start.frameDigest())));
    assertThrows(IllegalStateException.class, () -> view.resume(start));
    assertEquals(new Authority(head, permit), view.resume(head));
    control.assign(1, head, b);
    assertThrows(IllegalStateException.class, () -> view.resume(head));
    assertThrows(IllegalStateException.class, () -> view.committed(1));
  }

  @Test void successfulLookupCannotGrantAnOldWorkerPermissionToResume() {
    var worker = new PartitionSubmission(permit, start);
    worker.begin(update);
    var reply = control.submit(a, first);
    var next = control.assign(1, control.head(), b);
    assertEquals(Action.RESTORE_COMMITTED, worker.resolve(reply, null, null));
    assertThrows(IllegalStateException.class, () -> worker.resume(
        new Authority(control.head(), next.permit()), control.head()));
    assertThrows(IllegalStateException.class, () -> worker.begin(update));
  }
}
