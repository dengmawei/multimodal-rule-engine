package io.gewu.platform.control.application;

import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunTransfer.Refused;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.plan.AlarmChannel;
import io.gewu.platform.plan.SamplingChannel;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AlarmDeliveryLedgerTest extends AlarmLedgerFixture {
  @Test void freshStartAndFirstLeaseNeedAnIntactOrigin() {
    assertThrows(Refused.class, () -> partitions.alarmLedger().issue(start, approval, policy));
    assertThrows(SecurityException.class, () -> ledger.issue(command(false), approval, policy));
    assertNull(lease);
    assertTrue(rows.isEmpty());
    verify(db, never()).alarmHead(anyString());

    issue();
    assertEquals(List.of("run", "compute", "lease", "head", "details"), locks);
    assertEquals(1, rows.size());
    assertEquals(1, inspect().revision());
    assertThrows(Refused.class, this::issue);
    assertThrows(Refused.class, () -> ledger.inspect(start, id("another")));
    assertThrows(Refused.class, () -> partitions.alarmLedger().inspect(start, request));
    rows.clear();
    assertThrows(Refused.class, this::inspect);
    assertThrows(Refused.class, this::issue);
    assertTrue(rows.isEmpty());
  }

  @Test void evenAnEmptyLocalWitnessCannotReplaceExistingHistory() {
    issue();
    var second = partitions.alarmLedger();
    tx.executeWithoutResult(status -> second.created(decision));
    rows.clear();
    assertThrows(Refused.class, () -> second.issue(start, approval, policy));
    lease = null;
    var frame = frame(owner, 0, "empty");
    partitions.register(scope, worker, owner, frame);
    partitions.settle(scope, worker, owner, conclusion(frame, Outcome.NOT_COMMITTED));
    assertThrows(Refused.class, () -> second.issue(start, approval, policy));
    assertTrue(rows.isEmpty());
    assertNull(lease);
  }

  @Test void onlyCommittedCandidatesReceiveFormalPositionsAndBusinessKeys() {
    issue();
    var rejected = frame(owner, 2, "invalid");
    locks.clear();
    ledger.register(start, owner, rejected);
    assertEquals(List.of("run", "compute", "lease", "head", "details"), locks);
    var pending = inspect();
    assertEquals(2, pending.candidates());
    assertEquals(0, pending.notSent());
    assertEquals(owner.head(), pending.compute());
    assertEquals(Outcome.UNKNOWN, pending.latest().outcome());
    assertNull(rows.get(1L).businessDigest());
    assertThrows(Refused.class, () -> ledger.register(start, owner, rejected));
    assertThrows(Refused.class, () -> ledger.settle(start, owner, conclusion(rejected, Outcome.UNKNOWN)));
    assertEquals(pending, inspect());

    ledger.settle(start, owner, conclusion(rejected, Outcome.NOT_COMMITTED));
    assertEquals("EXCLUDED", rows.get(1L).entryState());
    assertNull(rows.get(2L).deliverySeq());
    assertNull(rows.get(2L).envelopeDigest());
    assertThrows(Refused.class, () -> ledger.register(start, owner, rejected));
    var original = frame(owner, 2, "original");
    ledger.register(start, owner, original);
    var proof = conclusion(original, Outcome.COMMITTED);
    locks.clear();
    ledger.settle(start, owner, proof);
    assertEquals(List.of("run", "compute", "lease", "head", "details"), locks);
    var accepted = inspect();
    assertEquals(proof.requested(), accepted.compute());
    assertEquals(2, accepted.notSent());
    assertEquals(0, accepted.candidates());
    assertEquals(1L, rows.get(3L).deliverySeq().longValue());
    assertEquals(2L, rows.get(4L).deliverySeq().longValue());
    assertNotNull(rows.get(3L).businessDigest());
    assertNotNull(rows.get(3L).envelopeDigest());
    ledger.settle(start, owner, proof);
    assertEquals(accepted, inspect());
    assertThrows(Refused.class, () -> ledger.settle(start, owner, conclusion(original, Outcome.NOT_COMMITTED)));

    var next = new Authority(accepted.compute(), owner.ownerEpoch(), owner.permitId(),
        Map.of(id("input"), 1L), owner.stateFormat(), null);
    assertEquals("ALARM_EVENT_CONFLICT", assertThrows(Refused.class,
        () -> ledger.register(start, next, frame(next, 1, "changed"))).getMessage());
    assertEquals(accepted, inspect());
    assertEquals(2, attempts.size());
  }

  @Test void rotatingOnlyDeliveryFencesBothOldCallbacksAndCannotClearUnknown() {
    issue();
    var frame = frame(owner, 1, "first");
    ledger.register(start, owner, frame);
    var original = inspect();
    ledger.rotate(start, owner, 8);
    var fenced = inspect();
    assertEquals(original.latest(), fenced.latest());
    assertEquals(8, fenced.leaseEpoch());
    assertEquals(1, fenced.candidates());
    assertEquals(0, fenced.notSent());
    runs.requireCurrent(scope, worker, owner);
    assertThrows(Refused.class, () -> partitions.checkDelivery(scope, worker, owner, 7, start.digest()));
    assertThrows(Refused.class, () -> ledger.check(start, owner));
    for (var outcome : List.of(Outcome.COMMITTED, Outcome.NOT_COMMITTED))
      assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class,
          () -> ledger.settle(start, owner, conclusion(frame, outcome))).getMessage());
    assertThrows(Refused.class, () -> ledger.register(start, owner, frame));
    assertThrows(Refused.class, () -> ledger.rotate(start, owner, 9));
    // 私自将新代拼回旧 START 会改变原签发摘要，不能据此清除早先的未决意向。
    var writers = new ArrayList<>(start.writers());
    var old = start.deliveryWriter();
    writers.set(2, new SamplingChannel.Writer(old.origin(), old.epoch(), old.permit(), old.format(), 2, 8));
    var changed = new AlarmChannel.Start(worker, start.receipt(), start.storage(), writers, start.until(),
        start.sourceTopicId(), start.nextOffset(), start.marks(), binding);
    assertNotEquals(start.digest(), changed.digest());
    assertThrows(Refused.class, () -> ledger.settle(changed, owner, conclusion(frame, Outcome.NOT_COMMITTED)));
    assertEquals(fenced, inspect());
    assertEquals("CANDIDATE", rows.get(1L).entryState());
  }

  @Test void staleRegistrationWithoutPendingAlsoRollsBack() {
    issue();
    ledger.rotate(start, owner, 8);
    var prior = inspect();
    assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class,
        () -> ledger.register(start, owner, frame(owner, 1, "stale"))).getMessage());
    assertTrue(attempts.isEmpty());
    assertEquals(prior, inspect());
    live = false;
    assertThrows(Refused.class, this::inspect);
  }

  @Test void rollingBackANewStartCannotMintAnEmptyWitness() {
    var fresh = partitions.alarmLedger();
    tx.executeWithoutResult(status -> {
      fresh.created(decision);
      status.setRollbackOnly();
    });
    assertThrows(Refused.class, () -> fresh.issue(start, approval, policy));
    assertTrue(rows.isEmpty());
    assertNull(lease);
  }

  @Test void missingLeaseOrRevertedLeaseCannotDeriveCurrentAuthorityFromHead() {
    issue();
    var old = lease;
    var oldHead = rows.get(0L);
    ledger.check(start, owner);
    ledger.rotate(start, owner, 8);
    lease = null;
    assertThrows(Refused.class, this::inspect);
    lease = old;
    assertThrows(Refused.class, this::inspect);
    rows.put(0L, oldHead);
    assertThrows(Refused.class, () -> ledger.check(start, owner));
    assertThrows(Refused.class, () -> ledger.register(start, owner, frame(owner, 1, "old")));
    assertTrue(attempts.isEmpty());
    assertEquals(1, rows.size());
  }

  @Test void readOnlyOriginalAfterRotationNeedsBothEvidenceAndOriginalIdentity() {
    issue();
    var frame = frame(owner, 1, "trigger");
    ledger.register(start, owner, frame);
    var candidate = inspect().latest().candidate();
    ledger.rotate(start, owner, 8);
    var before = inspect();
    clearInvocations(db);
    assertEquals(before.latest(), ledger.lookup(start, owner, null));
    assertEquals(before.latest(), ledger.lookup(start, owner, candidate));
    assertEquals(before, inspect());
    verify(db, never()).register(any(), anyString(), anyString(), anyString());
    verify(db, never()).settle(anyString(), anyString(), anyString(), anyString());
    verify(db, never()).replaceAlarmHead(anyString(), anyLong(), any());
    verify(db, never()).issue(anyString(), anyLong(), anyString());
    rows.remove(1L);
    assertThrows(Refused.class, () -> ledger.lookup(start, owner, candidate));
    assertThrows(Refused.class, () -> ledger.lookup(start, owner, null));
  }

  @Test void outerRollbackDoesNotMoveTheIndependentWitness() {
    tx.executeWithoutResult(status -> {
      issue();
      assertNotNull(lease);
      status.setRollbackOnly();
    });
    assertNull(lease);
    assertTrue(rows.isEmpty());
    issue();
    var empty = inspect();
    tx.executeWithoutResult(status -> {
      ledger.rotate(start, owner, 8);
      status.setRollbackOnly();
    });
    assertEquals(empty, inspect());

    var frame = frame(owner, 1, "trigger");
    tx.executeWithoutResult(status -> {
      ledger.register(start, owner, frame);
      assertEquals(2, rows.size());
      status.setRollbackOnly();
    });
    assertEquals(empty, inspect());
    assertTrue(attempts.isEmpty());
    ledger.register(start, owner, frame);
    var pending = inspect();
    var proof = conclusion(frame, Outcome.COMMITTED);
    tx.executeWithoutResult(status -> {
      ledger.settle(start, owner, proof);
      assertEquals("COMMITTED", rows.get(1L).entryState());
      status.setRollbackOnly();
    });
    assertEquals(pending, inspect());
    assertEquals("CANDIDATE", rows.get(1L).entryState());
    // 故障发生在最外层提交后，原号读回不重发、也不重写头。
    var failure = assertThrows(IllegalStateException.class, () -> {
      ledger.settle(start, owner, proof);
      throw new IllegalStateException("TEST_REPLY_LOST");
    });
    assertEquals("TEST_REPLY_LOST", failure.getMessage());
    clearInvocations(db);
    var observed = inspect();
    assertEquals(proof.requested(), observed.compute());
    assertEquals(1, observed.notSent());
    assertEquals(observed, inspect());
    verify(db, never()).replaceAlarmHead(anyString(), anyLong(), any());
    verify(db, never()).issue(anyString(), anyLong(), anyString());
    verify(db, never()).settle(anyString(), anyString(), anyString(), anyString());
  }

  @Test void failedHeadCompareAndSetRollsBackOriginalAndDetails() {
    issue();
    var empty = inspect();
    var frame = frame(owner, 2, "candidate");
    failReplace = true;
    assertThrows(Refused.class, () -> ledger.register(start, owner, frame));
    assertEquals(empty, inspect());
    assertTrue(attempts.isEmpty());
    failReplace = false;
    ledger.register(start, owner, frame);
    var pending = inspect();
    failReplace = true;
    assertThrows(Refused.class, () -> ledger.settle(start, owner, conclusion(frame, Outcome.COMMITTED)));
    assertEquals(pending, inspect());
    assertNull(rows.get(1L).deliverySeq());
  }

  @Test void missingOrSubstitutedRowsAndJointRollbackNeverMeanFresh() {
    issue();
    var frame = frame(owner, 2, "original");
    ledger.register(start, owner, frame);
    var proof = conclusion(frame, Outcome.COMMITTED);
    var saved = Map.copyOf(rows);
    var unknown = attempts.get(last);
    rows.remove(2L);
    assertThrows(Refused.class, () -> ledger.settle(start, owner, proof));
    assertEquals(unknown, attempts.get(last));
    var row = saved.get(2L);
    rows.put(2L, new AlarmEntry(2, row.frameDigest(), row.frameOrdinal(), "CANDIDATE", 1, null,
        null, null, saved.get(1L).entryBody()));
    assertThrows(Refused.class, this::inspect);
    rows.putAll(saved);
    ledger.settle(start, owner, proof);
    rows.putAll(saved);
    attempts.put(last, unknown);
    assertThrows(Refused.class, this::inspect);
    assertThrows(Refused.class, () -> ledger.settle(start, owner, proof));
    rows.clear();
    attempts.clear();
    lease = null;
    assertThrows(Refused.class, this::issue);
  }

  @Test void anEmptyOutputMovesOnlyComputeAndLargeBatchesUsePages() {
    issue();
    var empty = frame(owner, 0, "empty");
    ledger.register(start, owner, empty);
    assertEquals(0, inspect().candidates());
    ledger.settle(start, owner, conclusion(empty, Outcome.COMMITTED));
    assertEquals(0, inspect().notSent());
    assertEquals(1, rows.size());
    var next = new Authority(inspect().compute(), owner.ownerEpoch(), owner.permitId(),
        Map.of(id("input"), 1L), owner.stateFormat(), null);
    var frame = frame(next, 129, "alarm");
    clearInvocations(db);
    ledger.register(start, next, frame);
    ledger.settle(start, next, conclusion(frame, Outcome.COMMITTED));
    assertEquals(129, inspect().notSent());
    assertEquals(129L, rows.get(129L).deliverySeq().longValue());
    verify(db, times(2)).insertAlarmEntries(eq(key), anyList());
    verify(db, times(2)).decideAlarmEntries(eq(key), anyString(), anyList());
  }
}
