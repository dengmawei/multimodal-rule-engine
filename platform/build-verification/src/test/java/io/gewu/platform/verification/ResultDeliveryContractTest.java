package io.gewu.platform.verification;

import static io.gewu.platform.verification.RecoverySamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class ResultDeliveryContractTest {
  /** 目标样例用一次登记同时保存生效内容和回执。查询只读，不经过发送路径。 */
  private static final class Destination {
    private record Applied(String effect, Receipt receipt) {}

    private final Map<Identity, Applied> stored = new LinkedHashMap<>();
    private int sends;

    List<String> effects() {
      return stored.values().stream().map(Applied::effect).toList();
    }

    Receipt write(Attempt attempt, byte[] bytes) {
      sends++;
      if (!attempt.payloadDigest().equals(PackageDigest.ofBytes(bytes))) {
        throw new IllegalArgumentException("传输内容损坏");
      }

      var existing = stored.get(attempt.effectId());
      if (existing != null) {
        var original = existing.receipt();
        if (!original.target().equals(attempt.target())
            || !original.payloadDigest().equals(attempt.payloadDigest())) {
          throw new IllegalArgumentException("同一交付身份的内容冲突");
        }
        return original;
      }

      var receipt = new Receipt(attempt.target(), attempt.effectId(), attempt.payloadDigest(),
          new Identity("receipt-" + (stored.size() + 1)));
      var mean = WorkerPreparationCodec.read(bytes, Mean.class);
      var effect = attempt.target().targetId().value() + "=" + mean.meanC();
      stored.put(attempt.effectId(), new Applied(effect, receipt));
      return receipt;
    }

    Inquiry query(Attempt attempt, boolean available) {
      var found = available ? stored.get(attempt.effectId()) : null;
      return found == null ? new Inquiry(attempt, Finding.UNKNOWN, null)
          : new Inquiry(attempt, Finding.APPLIED, found.receipt());
    }
  }

  private static Progress reserve(PartitionCommit frame, Progress current, String effect) {
    var head = frame.reference();
    var authority = new Authority(head, OWNER);
    return frame.reserveDelivery(authority, OWNER, new Confirmation(head, head), current, payload(effect));
  }

  record Example(
      PartitionCommit commit, Boundary reference, Identity triggerId, Identity outputId,
      Attempt attempt, Identity attemptId, Receipt receipt) {}

  @Test
  void workerControlAndAdapterShareTheFrozenWireExample() throws IOException {
    Example expected;
    try (var stream = getClass().getResourceAsStream("/partition-recovery/v1/lost-second.json")) {
      expected = WorkerPreparationCodec.read(Objects.requireNonNull(stream).readAllBytes(), Example.class);
    }
    var steps = steps("lostSecond");
    var one = frame(START, OWNER, steps.get(0));
    var two = frame(one.reference(), OWNER, steps.get(1));
    var three = frame(two.reference(), OWNER, steps.get(2));
    assertEquals(expected.commit(), three);
    assertEquals(expected.reference(), three.reference());

    var delivery = three.outbox().get(0);
    assertEquals(expected.triggerId(), delivery.result().trigger().triggerId());
    assertEquals(expected.outputId(), delivery.result().outputId());
    var open = reserve(three, delivery.pending(), "A=30");
    assertEquals(expected.attempt(), open.attempt());
    assertEquals(expected.attemptId(), open.attempt().attemptId());
    assertEquals(State.ACKNOWLEDGED, open.acknowledge(expected.receipt()).state());
  }

  @Test
  void lostSecondAckOnlyAddsConfirmation() {
    lostAck("lostSecond", "A=30", 2);
  }

  @Test
  void lostThirdAckOnlyAddsConfirmation() {
    lostAck("lostThird", "A=35", 3);
  }

  private void lostAck(String branch, String lostPayload, int lostNumber) {
    var target = new Destination();
    var cursor = START;
    var confirmed = new ArrayList<Identity>();
    Progress open = null;
    int faults = 0;
    for (var step : steps(branch)) {
      // 样本中的 RETRY 表示恢复原交付。在目标已落地的分支，只查询并补确认。
      if (step.outcome().equals("RETRY")) {
        assertNotNull(open);
        assertEquals(trigger(step.position()), open.delivery().result().trigger());
        var answer = exchange(target.query(open.attempt(), true), Inquiry.class);
        var ack = open.reconcile(answer);
        assertEquals(State.ACKNOWLEDGED, ack.state());
        assertEquals(1, ack.attemptNo());
        assertSame(ack, ack.acknowledge(answer.receipt()));
        confirmed.add(ack.receiptId());
        open = null;
        continue;
      }

      assertNull(open);
      var frame = exchange(frame(cursor, OWNER, step), PartitionCommit.class);
      frame.requireAppend(new Authority(cursor, OWNER));
      cursor = frame.reference();
      if (frame.outbox().isEmpty()) continue;

      var delivery = frame.outbox().get(0);
      String effect = step.effects().get(0);
      var reserved = reserve(frame, delivery.pending(), effect);
      var attempt = exchange(reserved.attempt(), Attempt.class);
      var receipt = target.write(attempt, payload(effect));
      if (step.outcome().equals("ACK_LOST")) {
        faults++;
        assertEquals(lostNumber, target.sends);
        assertEquals(lostPayload, effect);
        open = exchange(reserved, Progress.class);
        assertEquals(State.UNKNOWN, open.state());
        assertSame(open, open.reconcile(exchange(target.query(attempt, false), Inquiry.class)));
        assertThrows(IllegalStateException.class, () -> reserve(frame, reserved, effect));
      } else {
        confirmed.add(reserved.acknowledge(exchange(receipt, Receipt.class)).receiptId());
      }
    }

    assertNull(open);
    assertEquals(1, faults);
    assertEquals(4, cursor.commitSeq());
    assertEquals(3, target.sends);
    assertEquals(List.of("A=25", "A=30", "A=35"), target.effects());
    assertEquals(List.of("receipt-1", "receipt-2", "receipt-3"), confirmed.stream().map(Identity::value).toList());
  }

  private static PartitionCommit firstOutput() {
    var normal = steps("normal");
    var waiting = frame(START, OWNER, normal.get(0));
    return frame(waiting.reference(), OWNER, normal.get(1));
  }

  @Test
  void retryKeepsEffectButRequiresConclusiveEvidenceForThisAttempt() {
    var frame = firstOutput();
    var delivery = frame.outbox().get(0);
    var first = reserve(frame, delivery.pending(), "A=25");
    var excluded = exchange(new Inquiry(first.attempt(), Finding.NOT_APPLIED, null), Inquiry.class);
    var second = reserve(frame, first.reconcile(excluded), "A=25");

    assertEquals(first.delivery(), second.delivery());
    assertEquals(first.attempt().effectId(), second.attempt().effectId());
    assertNotEquals(first.attempt().attemptId(), second.attempt().attemptId());
    assertEquals(2, second.attempt().attemptNo());
    assertThrows(IllegalArgumentException.class, () -> second.reconcile(excluded));
    assertThrows(IllegalArgumentException.class, () -> new Inquiry(second.attempt(), Finding.APPLIED, null));
  }

  @Test
  void sourcePositionOrdinalAndFrozenBindingDistinguishNewEffects() {
    var original = delivery(103, A, 0, "A=35");
    var replay = delivery(103, A, 0, "A=35");
    var fresh = delivery(104, A, 0, "A=35");
    var another = delivery(103, A, 1, "A=35");
    var rebound = delivery(103, new Target(A.targetId(), new Revision("8")), 0, "A=35");
    assertEquals(original.effectId(), replay.effectId());
    assertEquals(original.payloadDigest(), fresh.payloadDigest());
    assertNotEquals(original.result().outputId(), fresh.result().outputId());
    assertNotEquals(original.result().outputId(), another.result().outputId());
    assertEquals(original.result(), rebound.result());
    assertNotEquals(original.effectId(), rebound.effectId());

    var target = new Destination();
    for (var d : List.of(original, replay, fresh)) {
      target.write(new Attempt(A, d.effectId(), d.payloadDigest(), 1), payload("A=35"));
    }
    assertEquals(List.of("A=35", "A=35"), target.effects());
  }

  @Test
  void targetAndControllerRejectChangedContentWithoutChangingTheOriginalCommit() {
    var frame = firstOutput();
    var proof = frame.reference();
    var original = frame.outbox().get(0);
    var changed = delivery(101, A, 0, "A=99");
    assertEquals(original.effectId(), changed.effectId());
    var conflict = assertThrows(IllegalArgumentException.class, () -> reserve(frame, original.pending(), "A=99"));
    assertEquals("DELIVERY_CONTENT_CONFLICT", conflict.getMessage());
    assertThrows(IllegalArgumentException.class, () -> reserve(frame, changed.pending(), "A=99"));

    var open = reserve(frame, original.pending(), "A=25");
    var target = new Destination();
    var receipt = target.write(open.attempt(), payload("A=25"));
    var badAttempt = new Attempt(A, changed.effectId(), changed.payloadDigest(), 2);
    assertThrows(IllegalArgumentException.class, () -> target.write(badAttempt, payload("A=99")));
    for (var invalid : List.of(
        new Receipt(A, changed.effectId(), changed.payloadDigest(), receipt.receiptId()),
        new Receipt(B, receipt.effectId(), receipt.payloadDigest(), receipt.receiptId()),
        new Receipt(A, new Identity("other"), receipt.payloadDigest(), receipt.receiptId()))) {
      assertThrows(IllegalArgumentException.class, () ->
          open.reconcile(new Inquiry(open.attempt(), Finding.APPLIED, invalid)));
    }

    assertEquals(proof, frame.reference());
    assertEquals(List.of("A=25"), target.effects());
    assertEquals(State.UNKNOWN, open.state());
    var ack = open.reconcile(target.query(open.attempt(), true));
    assertEquals(receipt.receiptId(), ack.receiptId());
    var conflicting = new Receipt(A, receipt.effectId(), receipt.payloadDigest(), new Identity("other-receipt"));
    assertThrows(IllegalArgumentException.class, () -> ack.acknowledge(conflicting));
    assertThrows(IllegalStateException.class, () -> reserve(frame, ack, "A=25"));
  }

  @Test
  void twoTargetsConfirmIndependentlyAndOnlyANewHolderMayDispatchAfterHandoff() {
    var partition = partition("V4", "mean", "p0");
    var old = owner(partition, 7);
    var current = owner(partition, 8);
    var frame = frame(start(partition, 23), old, steps("addB").get(3));
    var a = frame.outbox().get(0);
    var b = frame.outbox().get(1);
    assertEquals(a.result().outputId(), b.result().outputId());
    assertEquals(a.payloadDigest(), b.payloadDigest());
    assertNotEquals(a.effectId(), b.effectId());

    var authority = new Authority(frame.reference(), current);
    var confirmed = new Confirmation(frame.reference(), authority.head());
    byte[] bytes = payload("A=35");
    assertThrows(IllegalStateException.class, () ->
        frame.reserveDelivery(authority, old, confirmed, a.pending(), bytes));
    var earlier = new Confirmation(frame.predecessor(), authority.head());
    assertThrows(IllegalArgumentException.class, () ->
        frame.reserveDelivery(authority, current, earlier, a.pending(), bytes));

    var openA = frame.reserveDelivery(authority, current, confirmed, a.pending(), bytes);
    var openB = frame.reserveDelivery(authority, current, confirmed, b.pending(), bytes);
    var receiptB = new Destination().write(openB.attempt(), bytes);
    assertEquals(State.ACKNOWLEDGED, openB.acknowledge(receiptB).state());
    assertThrows(IllegalArgumentException.class, () -> openA.acknowledge(receiptB));
    assertEquals(State.UNKNOWN, openA.state());
  }
}
