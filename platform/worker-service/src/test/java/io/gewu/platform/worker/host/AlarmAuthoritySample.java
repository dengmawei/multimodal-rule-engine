package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.AlarmFence.Scope;
import io.gewu.platform.worker.host.AlarmFence.Seal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 双泵原批的离线控制账样本。输入来自登记回调、已隔离的原批结论和两次已提交交付前缀。
 * 不实现 Holder，不签发命令，不驱动网络。只重放本例一笔排除、四笔提交和两笔原尝试。
 */
final class AlarmAuthoritySample {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private record Key(Identity request, Scope scope) {}
  private record Candidate(Boundary ref, List<Result> outputs) {}
  record Proof(DeliveryJournal.Anchor prefix, RuntimeDelivery delivery) {}
  private record Row(Boundary frame, Result result, Seal held, Proof confirmed) {
    String status() {
      if (held == null) return "NOT_SENT";
      return confirmed == null ? "ORIGINAL_UNKNOWN" : "CONFIRMED";
    }
  }

  /** 仅在原队列完成一次确认后，按固定日志绑定只读复核完整已提交前缀。HTTP 响应不足以产生证明。 */
  static Proof confirmed(SchedulerKafka kafka, KafkaBatchLog.Binding log, DeliveryJournal journal, Seal original) {
    var prefix = journal.anchor();
    PowerLog.verifyDelivery(kafka.settings(), log, original.scope().origin(), prefix);
    assertTrue(prefix.sequence() > original.anchor().sequence());
    var attempts = journal.item(original.attempt().effectId()).attempts();
    assertEquals(1, attempts.size());
    assertNull(attempts.get(0).exclusionProof());
    var applied = original.attempt().reconcile(attempts.get(0).delivery());
    assertNotNull(applied.confirmation());
    assertEquals(prefix, journal.anchor());
    return new Proof(prefix, applied);
  }

  // 样本只含两条明细，用按序全量相等表达头对明细的约束。生产持久头须另存版本、计数及完整性摘要。
  private record View(Key key, Boundary compute, Boundary excluded, Candidate pending, List<Row> rows) {
    List<String> statuses() { return rows.stream().map(Row::status).toList(); }
    void checkRows(List<Row> stored) {
      if (!rows.equals(stored)) throw new IllegalStateException("DETAIL_MISMATCH");
    }
    void restore(List<Row> stored, View independentLatest) {
      checkRows(stored);
      if (!equals(independentLatest)) throw new IllegalStateException("LATEST_UNPROVEN");
    }
  }

  private final Key key;
  private final List<Row> rows = new ArrayList<>();
  private Boundary compute;
  private Boundary excluded;
  private Candidate pending;
  private long epoch;

  private AlarmAuthoritySample(Key key, long epoch, boolean leaseHistory, boolean frameHistory) {
    if (leaseHistory || frameHistory) throw new IllegalStateException("HEAD_MISSING");
    this.key = key;
    this.epoch = epoch;
    compute = key.scope().origin();
  }

  private View read(Key original) {
    if (!key.equals(original)) throw new SecurityException("WRONG_COMMAND");
    return new View(key, compute, excluded, pending, List.copyOf(rows));
  }

  /** 登记收到完整原帧。结算只能收到原引用和结论，不能到结算时从查证响应补造候选。 */
  private void register(RuntimeCommit frame) {
    if (pending != null || CODEC.reference(frame).equals(excluded))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    assertEquals(compute, frame.predecessor());
    var results = frame.calculations().stream().flatMap(c -> c.results().stream()).toList();
    assertEquals(frame.handoffs().size(), results.size());
    assertTrue(results.size() <= 1);
    for (var result : results) {
      assertEquals(1, result.targets().size());
      var target = result.targets().get(0);
      assertEquals(key.scope().target().targetId(), target.targetId());
      assertEquals(key.scope().target().bindingRevision(), target.bindingVersion());
      assertEquals(frame.handoffs().get(0).payloadDigest(), target.payloadDigest());
    }
    pending = new Candidate(CODEC.reference(frame), results);
  }

  private void settle(Lookup original) {
    if (pending == null) throw new IllegalStateException("CANDIDATE_MISSING");
    switch (original.decide(pending.ref())) {
      case QUERY_ORIGINAL -> { return; }
      case RECHECK_FOR_RETRY -> {
        excluded = pending.ref();
        pending = null;
      }
      case RESTORE_COMMITTED -> {
        for (var result : pending.outputs()) {
          var business = result.targets().get(0).payloadRef();
          assertTrue(rows.stream().noneMatch(row -> row.result().targets().get(0).payloadRef().equals(business)));
          rows.add(new Row(pending.ref(), result, null, null));
        }
        compute = pending.ref();
        pending = null;
      }
    }
  }

  private void requireLease(long caller) {
    if (epoch != caller) throw new SecurityException("STALE_LEASE");
  }

  private int firstOpen() {
    for (int i = 0; i < rows.size(); i++) if (rows.get(i).confirmed() == null) return i;
    throw new IllegalStateException("NO_OPEN_ROW");
  }

  /** 首次写入与已持有回读分开。任一未决都不可用下一条覆盖。 */
  private boolean hold(long caller, Seal next) {
    requireLease(caller);
    if (pending != null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (rows.stream().anyMatch(row -> next.equals(row.held()))) return false;
    int index = firstOpen();
    var row = rows.get(index);
    if (row.held() != null) throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    assertEquals(key.scope(), next.scope());
    assertEquals(epoch, next.epoch());
    assertEquals(compute, next.anchor().scanned());
    assertEquals(row.frame(), next.attempt().committed());
    assertEquals(row.result().resultKey(), next.envelope());
    assertEquals(row.result().targets(), List.of(next.attempt().target()));
    rows.set(index, new Row(row.frame(), row.result(), next, null));
    return true;
  }

  private void confirm(long caller, Proof proof) {
    requireLease(caller);
    if (proof == null || proof.delivery().confirmation() == null) throw new IllegalStateException("PROOF_REQUIRED");
    if (rows.stream().anyMatch(row -> proof.equals(row.confirmed()))) return;
    int index = firstOpen();
    var row = rows.get(index);
    var held = Objects.requireNonNull(row.held());
    held.attempt().reconcile(proof.delivery());
    assertTrue(proof.prefix().sequence() > held.anchor().sequence());
    rows.set(index, new Row(row.frame(), row.result(), held, proof));
  }

  private void commit(AlarmTestLog source, int sequence) {
    var ref = source.journal.reference(sequence);
    var frame = source.registered.get(sequence);
    assertEquals(frame, source.journal.committed(ref));
    register(frame);
    assertEquals(ref, pending.ref());
    settle(source.journal.lookup(ref));
    assertEquals(ref, compute);
  }

  static void replay(Identity request, AlarmTestLog source, Seal first, Seal second, Proof trigger, Proof recovery) {
    var key = new Key(request, first.scope());
    assertEquals(5, source.registered.size());
    assertThrows(IllegalStateException.class, () -> new AlarmAuthoritySample(key, first.epoch(), true, false));
    assertThrows(IllegalStateException.class, () -> new AlarmAuthoritySample(key, first.epoch(), false, true));
    var account = new AlarmAuthoritySample(key, first.epoch(), false, false);
    var empty = account.read(key);
    assertEquals(source.origin, empty.compute());
    assertTrue(empty.rows().isEmpty());
    assertThrows(SecurityException.class, () -> account.read(new Key(new Identity("other"), first.scope())));

    var rejected = source.registered.get(0);
    account.register(rejected);
    var waiting = account.read(key);
    assertThrows(IllegalStateException.class, () -> account.hold(first.epoch(), first));
    assertThrows(IllegalStateException.class, () -> account.register(rejected));
    assertThrows(IllegalArgumentException.class, () -> account.settle(source.journal.lookup(source.journal.reference(1))));
    // 重开后的索引查不到被排除的摘要只会答 UNKNOWN。只有当时隔离旧生产者所得原结论能释放候选。
    var unknown = source.journal.lookup(waiting.pending().ref());
    assertEquals(Outcome.UNKNOWN, unknown.outcome());
    account.settle(unknown);
    assertEquals(waiting, account.read(key));
    assertEquals(Outcome.NOT_COMMITTED, source.excluded.outcome());
    account.settle(source.excluded);
    assertEquals(waiting.pending().ref(), account.read(key).excluded());
    assertEquals(empty.compute(), account.read(key).compute());
    assertTrue(account.read(key).rows().isEmpty());
    assertThrows(IllegalStateException.class, () -> account.register(rejected));
    assertThrows(IllegalStateException.class, () -> account.settle(source.excluded));

    account.commit(source, 1);
    assertTrue(account.compute.ownerEpoch() > rejected.ownerEpoch());
    assertNotEquals(waiting.pending().ref().frameDigest(), account.compute.frameDigest());
    assertEquals(waiting.pending().outputs(), List.of(account.rows.get(0).result()));
    assertEquals(List.of("NOT_SENT"), account.read(key).statuses());
    // 丢首答与已持有后发送前中断都只能留下相同的未知投影。样本不根据此状态推断目标是否收到。
    assertTrue(account.hold(first.epoch(), first));
    var held = account.read(key);
    assertEquals(List.of("ORIGINAL_UNKNOWN"), held.statuses());
    assertFalse(account.hold(first.epoch(), first));
    assertEquals(held, account.read(key));

    assertTrue(first.epoch() < second.epoch());
    account.epoch = second.epoch();
    assertFalse(account.hold(second.epoch(), first));
    assertThrows(SecurityException.class, () -> account.hold(first.epoch(), first));
    assertThrows(SecurityException.class, () -> account.confirm(first.epoch(), trigger));
    assertEquals(held, account.read(key));
    for (int sequence = 2; sequence <= 4; sequence++) account.commit(source, sequence);
    var outstanding = account.read(key);
    assertEquals(source.journal.current().head(), outstanding.compute());
    assertEquals(held.compute().ownerEpoch(), outstanding.compute().ownerEpoch());
    assertEquals(List.of("ORIGINAL_UNKNOWN", "NOT_SENT"), outstanding.statuses());
    assertThrows(IllegalStateException.class, () -> account.hold(second.epoch(), second));
    assertThrows(IllegalStateException.class, () -> account.confirm(second.epoch(), null));
    assertThrows(IllegalArgumentException.class, () -> account.confirm(second.epoch(), recovery));
    assertEquals(outstanding, account.read(key));

    account.confirm(second.epoch(), trigger);
    var before = account.read(key);
    assertEquals(List.of("CONFIRMED", "NOT_SENT"), before.statuses());
    account.confirm(second.epoch(), trigger);
    assertEquals(before, account.read(key));
    assertTrue(account.hold(second.epoch(), second));
    var after = account.read(key);
    assertEquals(List.of("CONFIRMED", "ORIGINAL_UNKNOWN"), after.statuses());
    assertEquals(before.compute(), after.compute());
    assertThrows(IllegalStateException.class, () -> after.checkRows(after.rows().subList(0, 1)));
    assertThrows(IllegalStateException.class, () -> after.checkRows(before.rows()));
    // 头和明细同时回退时自身完全一致，只有另一个可信最新位置才能揭示丢尾。
    before.checkRows(before.rows());
    assertThrows(IllegalStateException.class, () -> before.restore(before.rows(), after));
    assertThrows(IllegalStateException.class, () -> before.restore(before.rows(), null));
    // 不从待恢复的快照自身签发最新证明。这里只演示缺证和旧证的拒绝。
    assertThrows(IllegalStateException.class, () -> after.restore(after.rows(), before));
    assertFalse(account.hold(second.epoch(), second));
    account.confirm(second.epoch(), recovery);
    var done = account.read(key);
    assertEquals(List.of("CONFIRMED", "CONFIRMED"), done.statuses());
    assertFalse(account.hold(second.epoch(), first));
    assertFalse(account.hold(second.epoch(), second));
    assertEquals(done, account.read(key));
  }
}
