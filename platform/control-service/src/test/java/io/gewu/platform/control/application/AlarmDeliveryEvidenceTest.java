package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.AlarmDeliveryEvidence.*;
import io.gewu.platform.control.application.PartitionAuthority.Attempt;
import io.gewu.platform.control.domain.RunTransfer.Refused;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.RuntimeIdentities;
import java.util.*;
import org.junit.jupiter.api.*;
import static io.gewu.platform.control.application.ManagedRunSample.digest;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static io.gewu.platform.control.client.ControlJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只用内存事务和隔离的受信源替身。没有启动日志、读取目标或授予发送许可。 */
class AlarmDeliveryEvidenceTest extends AlarmLedgerFixture {
  private Proof supplied;
  private Runnable afterRead = () -> {};
  private int reads;
  private final AlarmDeliveryLedger account = new AlarmDeliveryLedger(partitions, runs, db, clock,
      (issued, requested, kind) -> {
        assertEquals(start, issued);
        reads++;
        var result = supplied;
        afterRead.run();
        return result;
      });

  @BeforeEach void setupEvidence() {
    tx.executeWithoutResult(status -> account.created(decision));
    when(db.originals(eq(key), anyList())).thenAnswer(call -> {
      locks.add("originals");
      List<String> frames = call.getArgument(1);
      return frames.stream().map(attempts::get).filter(Objects::nonNull)
          .filter(body -> read(body.getBytes(UTF_8), Attempt.class).outcome() == Outcome.COMMITTED).toList();
    });
    when(db.appendAlarmEvidence(eq(key), any(), anyString())).thenAnswer(call -> {
      locks.add("append");
      AlarmEntry row = call.getArgument(1);
      String suffix = call.getArgument(2);
      assertEquals("COMMITTED", row.entryState());
      assertTrue(suffix.startsWith("\n"));
      if (!row.equals(rows.get(row.entryNo())) || row.revisionNo() < 2 || row.revisionNo() > 3) return 0;
      rows.put(row.entryNo(), withBody(row, row.revisionNo() + 1, row.entryBody() + suffix));
      return 1;
    });
  }

  private static AlarmEntry withBody(AlarmEntry row, long revision, String body) {
    return new AlarmEntry(row.entryNo(), row.frameDigest(), row.frameOrdinal(), row.entryState(),
        revision, row.deliverySeq(), row.businessDigest(), row.envelopeDigest(), body);
  }

  private AlarmDeliveryLedger.Observation view() { return account.inspect(start, request); }

  private Authority commit(Authority current, RuntimeCommit frame) {
    var proof = conclusion(frame, Outcome.COMMITTED);
    account.register(start, current, frame);
    account.settle(start, current, proof);
    return new Authority(proof.requested(), current.ownerEpoch(), current.permitId(),
        Map.of(id("input"), frame.commitSeq()), current.stateFormat(), null);
  }

  private Authority first(int count) {
    account.issue(start, approval, policy);
    return commit(owner, frame(owner, count, "触发\n原件"));
  }

  private Proof reserve(long sequence, Boundary frame, int index, Anchor previous) {
    var targetRow = new Target(target.targetId(), target.bindingRevision(), id(digest("event" + index).value()),
        digest("触发\n原件" + index));
    var envelope = id("envelope-" + index);
    var result = new Result(id("sustained-alarm"), id("out"), envelope, new Revision("1"),
        1000, 1001L, List.of(targetRow));
    var output = RuntimeIdentities.outputId(frame.partition(), new BusinessKey(id("groups"), binding.groupId()), result);
    var effect = RuntimeIdentities.effectId(output, targetRow);
    var attempt = RuntimeIdentities.attemptId(effect, 1);
    var delivery = new RuntimeDelivery(2, frame, output, targetRow, effect, 1, attempt, null);
    return new Proof(Kind.RESERVE, start.digest(), 7, new Journal("cluster", "journal", "log", 5),
        new Request(sequence, frame, attempt), envelope, delivery, previous,
        new Anchor(previous == null ? 4 : previous.sequence() + 1, digest("reserve" + sequence),
            frame, null, owner.head()));
  }

  private Proof confirm(Proof reserve, Boundary release) {
    var d = reserve.delivery();
    var ack = new RuntimeDelivery(2, d.committed(), d.outputId(), d.target(), d.effectId(), 1, d.attemptId(),
        new RuntimeDelivery.Confirmation(id("receipt-" + reserve.request().sequence()), 2000));
    return new Proof(Kind.CONFIRM, reserve.startDigest(), reserve.epoch(), reserve.journal(), reserve.request(),
        reserve.envelope(), ack, reserve.anchor(), new Anchor(reserve.anchor().sequence() + 1,
        digest("confirm" + reserve.request().sequence()), reserve.anchor().scanned(), null, release));
  }

  private State apply(Authority current, Proof proof) {
    supplied = proof;
    return proof.kind() == Kind.RESERVE ? account.hold(start, current, proof.request())
        : account.confirm(start, current, proof.request());
  }

  @Test void absentSourceAndMissingCommittedEvidenceNeverAuthorizeAHold() {
    issue();
    var frame = frame(owner, 1, "触发\n原件");
    ledger.register(start, owner, frame);
    var committed = conclusion(frame, Outcome.COMMITTED);
    ledger.settle(start, owner, committed);
    var current = new Authority(committed.requested(), owner.ownerEpoch(), owner.permitId(),
        Map.of(id("input"), 1L), owner.stateFormat(), null);
    var request = reserve(1, current.head(), 0, null).request();
    var initial = inspect();
    assertEquals("ALARM_DELIVERY_UNPROVEN", assertThrows(Refused.class,
        () -> ledger.hold(start, current, request)).getMessage());
    assertThrows(Refused.class, () -> ledger.confirm(start, current, request));
    assertEquals(initial, inspect());
    verify(db, never()).appendAlarmEvidence(anyString(), any(), anyString());
  }

  @Test void lostReplyAndInterruptionBeforeSendLeaveOnlyTheOriginalAttempt() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    var ack = confirm(hold, current.head());
    var initial = view();
    assertEquals(State.NOT_SENT, initial.firstOpen().state());
    assertEquals(1, initial.notSent());
    assertEquals(0, initial.unknown());
    assertEquals(0, initial.confirmed());
    assertThrows(Refused.class, () -> apply(current, ack));
    assertEquals(initial, view());

    locks.clear();
    var failure = assertThrows(IllegalStateException.class, () -> {
      assertEquals(State.UNKNOWN, apply(current, hold));
      throw new IllegalStateException("TEST_HOLD_REPLY_LOST");
    });
    assertEquals("TEST_HOLD_REPLY_LOST", failure.getMessage());
    assertEquals(List.of("run", "compute", "lease", "head", "details",
        "run", "compute", "originals", "lease", "head", "details", "append"), locks);
    var held = view();
    assertEquals(1, held.unknown());
    assertEquals(0, held.notSent());
    assertEquals(hold.request(), held.firstOpen().request());
    assertEquals(hold.envelope(), held.firstOpen().envelope());
    assertEquals(hold.delivery().target(), held.firstOpen().target());
    assertEquals(hold.delivery().effectId(), held.firstOpen().effect());
    assertEquals(hold.anchor(), held.firstOpen().anchor());
    assertNull(held.firstOpen().receipt());
    assertNull(held.lastConfirmed());
    assertEquals(current.head(), held.compute());
    assertEquals(request, held.request());

    clearInvocations(db);
    supplied = null;
    assertThrows(Refused.class, () -> account.confirm(start, current, hold.request()));
    assertEquals(State.UNKNOWN, apply(current, hold));
    int before = reads;
    assertEquals(held, view());
    assertEquals(held.latest(), account.lookup(start, current, current.head()));
    assertEquals(before, reads);
    verify(db, never()).appendAlarmEvidence(anyString(), any(), anyString());
    verify(db, never()).replaceAlarmHead(anyString(), anyLong(), any());
    verify(db, never()).issue(anyString(), anyLong(), anyString());

    assertEquals(State.CONFIRMED, apply(current, ack));
    var done = view();
    assertEquals(1, done.confirmed());
    assertEquals(0, done.notSent());
    assertEquals(0, done.unknown());
    assertNull(done.firstOpen());
    assertEquals(ack.delivery().confirmation(), done.lastConfirmed().receipt());
    assertEquals(ack.anchor(), done.lastConfirmed().anchor());
    assertEquals(State.CONFIRMED, apply(current, ack));
    assertEquals(State.CONFIRMED, apply(current, hold));
    assertEquals(done, view());
    verify(db, times(1)).appendAlarmEvidence(eq(key), any(), anyString());
    verify(db, times(1)).replaceAlarmHead(eq(key), anyLong(), any());
  }

  @Test void firstOpenAndExactJournalChainSurviveTheLastReceipt() {
    var current = first(2);
    var hold = reserve(1, current.head(), 0, null);
    var ack = confirm(hold, owner.head());
    var next = reserve(2, current.head(), 1, ack.anchor());
    assertThrows(Refused.class, () -> apply(current, next));
    assertEquals(State.UNKNOWN, apply(current, hold));
    var pending = view();
    assertEquals(1, pending.unknown());
    assertEquals(1, pending.notSent());
    assertThrows(Refused.class, () -> apply(current, next));
    assertThrows(Refused.class, () -> apply(current, confirm(hold, current.head())));
    assertEquals(pending, view());
    assertEquals(State.CONFIRMED, apply(current, ack));
    assertEquals(next.request(), view().firstOpen().request());
    assertThrows(Refused.class, () -> apply(current, reserve(2, current.head(), 1, hold.anchor())));
    assertEquals(State.UNKNOWN, apply(current, next));
    var second = view();
    assertEquals(State.CONFIRMED, apply(current, hold));
    assertEquals(second, view());
    assertThrows(Refused.class, () -> apply(current, confirm(next, owner.head())));
    assertEquals(State.CONFIRMED, apply(current, confirm(next, current.head())));
    assertEquals(2, view().confirmed());
    assertNull(view().firstOpen());
  }

  @Test void failedCompareAndSetAndOuterRollbackCannotMoveEitherWitness() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    for (var proof : List.of(hold, confirm(hold, current.head()))) {
      var before = view();
      var saved = Map.copyOf(rows);
      failReplace = true;
      assertThrows(Refused.class, () -> apply(current, proof));
      failReplace = false;
      assertEquals(saved, rows);
      assertEquals(before, view());
      tx.executeWithoutResult(status -> {
        apply(current, proof);
        assertNotEquals(saved, rows);
        status.setRollbackOnly();
      });
      assertEquals(saved, rows);
      assertEquals(before, view());
      apply(current, proof);
      assertEquals(before.revision() + 1, view().revision());
    }
    assertEquals(1, view().confirmed());
  }

  @Test void revocationOrLeaseRotationWhileReadingCannotInstallTheProof() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    afterRead = () -> live = false;
    assertThrows(Refused.class, () -> apply(current, hold));
    live = true;
    assertEquals(1, view().notSent());
    afterRead = () -> {};
    assertEquals(State.UNKNOWN, apply(current, hold));
    var original = view().firstOpen();
    afterRead = () -> account.rotate(start, current, 8);
    assertThrows(Refused.class, () -> apply(current, confirm(hold, current.head())));
    assertEquals(original, view().firstOpen());
    assertEquals(8, view().leaseEpoch());
    runs.requireCurrent(scope, worker, current);
    afterRead = () -> {};
    assertThrows(Refused.class, () -> apply(current, hold));
    assertThrows(Refused.class, () -> apply(current, confirm(hold, current.head())));
    assertEquals(1, view().unknown());
    assertEquals(0, view().confirmed());
    assertThrows(Refused.class, () -> partitions.alarmLedger().inspect(start, request));
  }

  @Test void missingOriginalOrRollbackToBeforeTheHoldStopsFurtherWrites() {
    var first = first(1);
    var hold = reserve(1, first.head(), 0, null);
    var current = commit(first, frame(first, 0, "empty"));
    var digest = first.head().frameDigest().value();
    var original = attempts.remove(digest);
    assertThrows(Refused.class, () -> apply(current, hold));
    attempts.put(digest, original);
    var previous = Map.copyOf(rows);
    assertEquals(State.UNKNOWN, apply(current, hold));
    rows.putAll(previous);
    assertThrows(Refused.class, this::view);
    assertThrows(Refused.class, () -> apply(current, hold));
    assertThrows(Refused.class, () -> apply(current, confirm(hold, first.head())));
  }

  private static Proof alter(Proof proof, Journal journal, Identity envelope, RuntimeDelivery delivery,
                             Anchor previous, Anchor anchor) {
    return new Proof(proof.kind(), proof.startDigest(), proof.epoch(), journal, proof.request(),
        envelope, delivery, previous, anchor);
  }

  @Test void wrongPhysicalJournalBindingAndStaleFrontierAreRejected() {
    var current = first(1);
    var original = view();
    var hold = reserve(1, current.head(), 0, null);
    assertEquals(hold.journal(), Journal.of(start));
    assertThrows(Refused.class, () -> new Anchor(4, digest("unresolved"), owner.head(), current.head(), owner.head()));
    for (var journal : List.of(new Journal("another", "journal", "log", 5),
        new Journal("cluster", "other", "log", 5), new Journal("cluster", "journal", "recreated", 5),
        new Journal("cluster", "journal", "log", 4))) {
      var wrong = alter(hold, journal, hold.envelope(), hold.delivery(), null, hold.anchor());
      assertThrows(Refused.class, () -> apply(current, wrong));
    }
    var mismatch = new Proof(Kind.RESERVE, digest("changed-endpoint"), 7, hold.journal(),
        hold.request(), hold.envelope(), hold.delivery(), null, hold.anchor());
    assertThrows(SecurityException.class, () -> apply(current, mismatch));
    assertThrows(Refused.class, () -> apply(owner, hold));
    supplied = hold;
    assertThrows(Refused.class, () -> account.hold(start, current,
        new Request(1, current.head(), id("other-attempt"))));
    assertEquals(original, view());
    verify(db, never()).appendAlarmEvidence(anyString(), any(), anyString());
  }

  @Test void noSubstitutionOfEventEnvelopePayloadEffectOrReceipt() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    var d = hold.delivery();
    var t = d.target();
    var before = view();
    assertThrows(Refused.class, () -> apply(current,
        alter(hold, hold.journal(), t.payloadRef(), d, null, hold.anchor())));
    for (var other : List.of(new Target(id("another"), t.bindingVersion(), t.payloadRef(), t.payloadDigest()),
        new Target(t.targetId(), new Revision("2"), t.payloadRef(), t.payloadDigest()),
        new Target(t.targetId(), t.bindingVersion(), id(digest("other-event").value()), t.payloadDigest()),
        new Target(t.targetId(), t.bindingVersion(), t.payloadRef(), digest("other-body")))) {
      var wrong = new RuntimeDelivery(2, current.head(), d.outputId(), other, d.effectId(), 1, d.attemptId(), null);
      assertThrows(IllegalArgumentException.class, () -> apply(current,
          alter(hold, hold.journal(), hold.envelope(), wrong, null, hold.anchor())));
    }
    for (var wrong : List.of(
        new RuntimeDelivery(2, current.head(), d.outputId(), t, id("other"), 1, d.attemptId(), null),
        new RuntimeDelivery(2, current.head(), d.outputId(), t, d.effectId(), 2, id("retry"), null))) {
      assertThrows(IllegalArgumentException.class, () -> apply(current,
          alter(hold, hold.journal(), hold.envelope(), wrong, null, hold.anchor())));
    }
    assertEquals(before, view());
    apply(current, hold);
    var ack = confirm(hold, current.head());
    var stale = new Anchor(hold.anchor().sequence(), digest("other"), current.head(), null, owner.head());
    assertThrows(Refused.class, () -> apply(current,
        alter(ack, ack.journal(), ack.envelope(), ack.delivery(), stale, ack.anchor())));
    assertThrows(Refused.class, () -> apply(current,
        alter(ack, ack.journal(), ack.envelope(), ack.delivery(), hold.anchor(), stale)));
    assertEquals(1, view().unknown());
    apply(current, ack);
    var done = view();
    var other = new RuntimeDelivery(2, current.head(), d.outputId(), t, d.effectId(), 1, d.attemptId(),
        new RuntimeDelivery.Confirmation(id("other-receipt"), 2000));
    assertThrows(Refused.class, () -> apply(current,
        alter(ack, ack.journal(), ack.envelope(), other, hold.anchor(), ack.anchor())));
    assertEquals(done, view());
  }

  /** 保留批内交接及原摘要，只为后续批分配另一组业务号和信封。 */
  private RuntimeCommit later(Authority current, int count, String label) {
    var original = frame(current, count, label);
    var calculation = original.calculations().get(0);
    var results = new ArrayList<Result>();
    for (var result : calculation.results()) {
      var t = result.targets().get(0);
      var next = new Target(t.targetId(), t.bindingVersion(), id(digest("event-" + label + results.size()).value()),
          t.payloadDigest());
      results.add(new Result(result.nodeId(), result.portId(), id(label + "-" + results.size()),
          result.revision(), result.effectiveAtMillis(), result.finalizedAtMillis(), List.of(next)));
    }
    return new RuntimeCommit(2, current.head(), current.ownerEpoch(), current.permitId(), original.commitSeq(),
        original.inputs(), original.stateFormat(), original.stateDigest(), original.pendingActions(),
        List.of(new Calculation(calculation.key(), calculation.sampleGroupId(), calculation.triggerId(), results)),
        original.handoffs());
  }

  @Test void confirmationCoversLaterPagesAndPendingSuffixWithoutAcquiringTheNextItem() {
    var first = first(2);
    var hold = reserve(1, first.head(), 0, null);
    var ack = confirm(hold, owner.head());
    apply(first, hold);
    var second = commit(first, later(first, 127, "later"));
    var pending = later(second, 129, "pending");
    account.register(start, second, pending);
    assertEquals(129, view().candidates());
    var suffix = Map.copyOf(rows.tailMap(2L));
    assertEquals(State.CONFIRMED, apply(second, ack));
    var view = view();
    assertEquals(second.head(), view.compute());
    assertEquals(Outcome.UNKNOWN, view.latest().outcome());
    assertEquals(129, view.candidates());
    assertEquals(128, view.notSent());
    assertEquals(1, view.confirmed());
    assertEquals(suffix, rows.tailMap(2L));
    var next = reserve(2, first.head(), 1, ack.anchor());
    assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(Refused.class, () -> apply(second, next)).getMessage());
    assertEquals(view, view());

    var removed = rows.remove(257L);
    assertThrows(Refused.class, this::view);
    rows.put(257L, removed);
    account.settle(start, second, conclusion(pending, Outcome.COMMITTED));
    assertEquals(257, view().notSent());
    assertEquals(0, view().candidates());
    assertEquals(1, view().confirmed());
    assertEquals(258L, rows.get(258L).deliverySeq().longValue());
    assertEquals(State.UNKNOWN, apply(viewOwner(), next));
    assertEquals(256, view().notSent());
  }

  private Authority viewOwner() {
    var head = view().compute();
    return new Authority(head, owner.ownerEpoch(), owner.permitId(), Map.of(id("input"), head.commitSeq()),
        owner.stateFormat(), null);
  }

  @Test void sameLeaseButHeadChangedDuringEvidenceReadRequiresFreshProofCheck() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    afterRead = () -> {
      var pending = later(current, 1, "rejected");
      account.register(start, current, pending);
      account.settle(start, current, conclusion(pending, Outcome.NOT_COMMITTED));
    };
    assertThrows(Refused.class, () -> apply(current, hold));
    assertEquals(Outcome.NOT_COMMITTED, view().latest().outcome());
    assertEquals(1, view().notSent());
    verify(db, never()).appendAlarmEvidence(anyString(), any(), anyString());
    afterRead = () -> {};
    assertEquals(State.UNKNOWN, apply(current, hold));
  }

  private record LegacyPrefix(long entries, long committed, PackageDigest digest) {}

  private String prefixJson() {
    return read(rows.get(0L).entryBody().getBytes(UTF_8), tools.jackson.databind.JsonNode.class)
        .path("prefix").toString();
  }

  @Test void oldHeadHasNoMarkerAndCannotSilentlyConsumeNewRows() {
    var current = first(1);
    var hold = reserve(1, current.head(), 0, null);
    var original = rows.get(1L).entryBody();
    var legacy = read(prefixJson().getBytes(UTF_8), LegacyPrefix.class);
    assertEquals(write(legacy), prefixJson());
    assertFalse(prefixJson().contains("evidenceFormat"));
    assertEquals(original, write(Lines.decode(rows.get(1L)).payload()));
    apply(current, hold);
    var held = rows.get(1L);
    assertArrayEquals((original + "\n" + write(hold)).getBytes(UTF_8), held.entryBody().getBytes(UTF_8));
    assertEquals(3, held.revisionNo());
    assertThrows(tools.jackson.core.JacksonException.class,
        () -> read(prefixJson().getBytes(UTF_8), LegacyPrefix.class));
    var marked = read(prefixJson().getBytes(UTF_8), AlarmDeliveryEntries.Prefix.class);
    assertEquals("alarm-lines-v1", marked.evidenceFormat());
    assertNotEquals(legacy.digest(), marked.digest());
    var missing = new AlarmDeliveryEntries.Prefix(marked.entries(), marked.committed(), marked.digest());
    var entries = new AlarmDeliveryEntries(db, start, null);
    tx.executeWithoutResult(status -> assertThrows(Refused.class, () -> entries.verify(missing, null)));
    var ack = confirm(hold, current.head());
    apply(current, ack);
    var confirmed = rows.get(1L);
    assertEquals(4, confirmed.revisionNo());
    assertEquals(held.entryBody() + "\n" + write(ack), confirmed.entryBody());
    assertNotEquals(marked.digest(), read(prefixJson().getBytes(UTF_8), AlarmDeliveryEntries.Prefix.class).digest());
    rows.put(1L, held);
    assertThrows(Refused.class, this::view);
  }

  @Test void onlyCanonicalCompleteSegmentsOfTheDeclaredRevisionAreAccepted() {
    var current = first(1);
    var original = rows.get(1L);
    var hold = reserve(1, current.head(), 0, null);
    var text = original.entryBody();
    var unusual = alter(hold, new Journal("中文\n集群", "journal", "log", 5),
        hold.envelope(), hold.delivery(), null, hold.anchor());
    var encoded = text + "\n" + write(unusual);
    assertEquals(2, encoded.split("\n", -1).length);
    assertEquals(unusual, Lines.decode(withBody(original, 3, encoded)).reserve());
    assertThrows(Refused.class, () -> apply(current, unusual));
    for (var bad : List.of(withBody(original, 1, text), withBody(original, 3, text),
        withBody(original, 2, encoded), withBody(original, 3, text + "\n"),
        withBody(original, 3, "\n" + write(hold)), withBody(original, 4, encoded + "\n"),
        withBody(original, 4, text + "\n\n" + write(hold)), withBody(original, 3, text + "\r\n" + write(hold)),
        withBody(original, 5, encoded + "\n{}\n{}")))
      assertThrows(Refused.class, () -> Lines.decode(bad));
    for (var bad : List.of(text + "{}", text.substring(0, text.length() - 1),
        write(hold) + "{}"))
      assertThrows(tools.jackson.core.JacksonException.class,
          () -> Lines.decode(withBody(original, 2, bad)));
    for (var bad : List.of(encoded + "{}", encoded.substring(0, encoded.length() - 1)))
      assertThrows(tools.jackson.core.JacksonException.class,
          () -> Lines.decode(withBody(original, 3, bad)));
    assertEquals(1, view().notSent());
  }

  @Test void mapperCanOnlyAppendOnTheExactOriginalAndRevision() throws Exception {
    var source = mock(javax.sql.DataSource.class);
    var config = io.gewu.platform.control.config.ControlPersistence.sessions(source).getConfiguration();
    var statement = config.getMappedStatement(
        io.gewu.platform.control.persistence.RunTransferMapper.class.getName() + ".appendAlarmEvidence");
    first(1);
    var sql = statement.getBoundSql(Map.of("partition", key, "row", rows.get(1L), "suffix", "\n{}"));
    var text = sql.getSql().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    assertTrue(text.contains("entry_body=concat(entry_body, ?)"));
    assertTrue(text.contains("revision_no in (2,3)"));
    assertTrue(text.contains("cast(entry_body as binary)=cast(? as binary)"));
    assertEquals(2, text.split("managed_alarm_delivery", -1).length);
    assertFalse(text.contains(" join ") || text.contains(";"));
    assertEquals(6, sql.getParameterMappings().size());
    verify(source, never()).getConnection();
  }
}
