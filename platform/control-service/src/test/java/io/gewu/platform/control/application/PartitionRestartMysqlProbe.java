package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.read;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.PartitionAuthority.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.json.RuntimeJsonCodec;
import java.util.*;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只由隔离脚本分阶段启动。各 JVM 通过原命令回读权威许可，不传递内存对象或复制数据库行。 */
final class PartitionRestartMysqlProbe extends PartitionRestartSample {
  interface Ledger {
    List<String> decisions();
    List<String> frames();
    List<Long> leases();
  }

  /** 重开后连幂等写也不允许。MyBatis 的增删改共用此入口，查询仍走正式授权和行锁。 */
  @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
  private static final class ReadOnly implements Interceptor {
    @Override public Object intercept(Invocation call) {
      throw new AssertionError("WRITE_DURING_ORIGINAL_LOOKUP");
    }
  }

  private final Ledger ledger;
  private final RunTransferMapper mapper;
  private final TransactionTemplate transaction;
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final RuntimeJsonCodec json = new RuntimeJsonCodec();
  private final Command start = cmd("start", 0, START, "v1", 1);
  private final Command blocked = cmd("blocked", 1, MOVE, "v1", 1);
  private final Command move = cmd("move", 1, MOVE, "v1", 1);
  private final Grant old;
  private final Authority owner;
  private final Boundary original;

  private PartitionRestartMysqlProbe(HikariDataSource pool, String phase) throws Exception {
    var sql = new SqlSessionTemplate(ControlPersistence.sessions(pool));
    if (phase.equals("verify-commit")) sql.getConfiguration().addInterceptor(new ReadOnly());
    ledger = sql.getMapper(Ledger.class);
    mapper = sql.getMapper(RunTransferMapper.class);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(pool));
    runs = new ManagedRunLifecycle(mapper, transaction, this);
    partitions = new PartitionAuthority(runs, mapper, clock);

    if (phase.equals("register")) {
      assertNull(mapper.current(scope));
      assertEquals("START", runs.execute(actor, start).result());
    }
    old = runs.lookup(actor, start).orElseThrow().state().grants().get(0);
    owner = authority(old, old.origin());
    original = json.reference(firstFrame(old));
  }

  public static void main(String[] args) throws Exception {
    try (var pool = ManagedRunMysqlProbe.openPool()) {
      var probe = new PartitionRestartMysqlProbe(pool, args[0]);
      switch (args[0]) {
        case "register" -> probe.register();
        case "rollback" -> probe.rollback();
        case "move" -> probe.takeOver();
        case "readback" -> probe.readBack();
        case "before-commit", "after-commit" -> probe.interrupt(args[0]);
        case "verify-rollback" -> probe.verifyRollback();
        case "verify-commit" -> {
          probe.verifyCommit();
          return;
        }
        default -> throw new IllegalArgumentException("UNKNOWN_PROBE_PHASE");
      }
    }
    // 结束业务连接池后重新读库，避免用事务内对象或会话缓存充当持久化证据。
    try (var pool = ManagedRunMysqlProbe.openPool()) {
      new PartitionRestartMysqlProbe(pool, "report").report(args[0]);
    }
  }

  private void report(String phase) {
    boolean moved = phase.equals("move") || phase.equals("readback");
    var state = read(mapper.current(scope).getBytes(UTF_8), State.class);
    assertEquals(runs.lookup(actor, moved ? move : start).orElseThrow().state(), state);
    var grant = state.grants().get(0);
    var current = authority(grant, grant.origin());
    var latest = partitions.latest(scope, grant.worker(), current).orElseThrow();
    var expected = moved ? json.reference(following(current, "replacement")) : original;
    assertEquals(expected, latest.candidate());
    assertEquals(current.head(), latest.before());
    assertEquals(grant.origin().positions(), latest.beforePositions());
    assertEquals(Map.of("in", moved ? 11L : 10L), latest.afterPositions());
    assertEquals(phase.equals("readback") ? Outcome.COMMITTED : Outcome.UNKNOWN, latest.outcome());
    boolean pending = mapper.pending(scope);
    assertEquals(latest.outcome() == Outcome.UNKNOWN, pending);
    long epoch = moved ? 8 : 7;
    partitions.checkDelivery(scope, grant.worker(), current, epoch, bindings);

    System.out.printf("partition-state %s revision=%d owner=%d lease=%d seq=%d in=%d->%d outcome=%s pending=%s%n",
        phase, state.revision(), grant.epoch(), epoch, latest.candidate().commitSeq(),
        latest.beforePositions().get("in"), latest.afterPositions().get("in"), latest.outcome(), pending);
  }

  @Override Attempt attempt() {
    return partitions.original(scope, first, owner, original).orElseThrow();
  }

  private void register() {
    partitions.issue(scope, owner, new Lease(first, 7, boundary + 1000, bindings));
    partitions.register(scope, first, owner, firstFrame(old));
    // 登记事务已提交，故意不提供计算结论，下一进程必须按原批查证。
    pending();
  }

  private void pending() {
    var expected = new Attempt(owner.head(), original, Map.of("in", 0L), Map.of("in", 10L), Outcome.UNKNOWN);
    assertEquals(expected, attempt());
    assertEquals(expected, partitions.latest(scope, first, owner).orElseThrow());
    assertTrue(mapper.pending(scope));
    assertTrue(runs.lookup(actor, move).isEmpty());
    partitions.checkDelivery(scope, first, owner, 7, bindings);
  }

  private void rollback() {
    pending();
    var other = new Boundary(original.partition(), old.epoch(), 1, digest("other"));
    assertTrue(partitions.original(scope, first, owner, other).isEmpty());
    refused("ATTEMPT_MISMATCH", () -> partitions.settle(scope, first, owner, new Lookup(2, other, Outcome.COMMITTED)));
    refused("ATTEMPT_MISMATCH", () -> partitions.settle(scope, first, owner, new Lookup(2, original, Outcome.UNKNOWN)));
    refused("QUERY_ORIGINAL_COMMIT", () -> partitions.register(scope, first, owner, firstFrame(old)));
    var denial = runs.execute(actor, blocked);
    assertEquals("QUERY_ORIGINAL_COMMIT", denial.result());
    assertEquals(runs.lookup(actor, start).orElseThrow().state(), denial.state());
    pending();

    // 故障只加在探针的外层事务。先证实三类写入都可见，再撤销并交由下个 JVM 查库。
    transaction.executeWithoutResult(status -> {
      writeTransfer();
      status.setRollbackOnly();
    });
    pending();
  }

  private void writeTransfer() {
    settle();
    var next = advance();
    partitions.issue(scope, next, new Lease(second, 8, boundary + 1000, bindings));
    partitions.checkDelivery(scope, second, next, 8, bindings);
    assertEquals("MOVE", runs.lookup(actor, move).orElseThrow().result());
  }

  /** 只在专用子 JVM 内中断。回调前核对真实写入，不能把启动失败或普通异常视为已到断点。 */
  private void interrupt(String phase) {
    pending();
    boolean before = phase.equals("before-commit");
    transaction.executeWithoutResult(status -> {
      assertTrue(status.isNewTransaction());
      writeTransfer();
      assertEquals(before ? List.of("move", "start") : List.of("blocked", "move", "start"),
          ledger.decisions());
      assertEquals(List.of(original.frameDigest().value()), ledger.frames());
      assertEquals(List.of(7L, 8L), ledger.leases());
      assertFalse(status.isRollbackOnly());

      // beforeCommit 时连接仍持有未提交事务，afterCommit 时 JDBC 已确认且调用方尚未收到返回值。
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void beforeCommit(boolean readOnly) {
          assertFalse(readOnly);
          if (before) halt(71);
        }

        @Override public void afterCommit() {
          if (!before) halt(72);
        }

        private void halt(int code) {
          System.out.println("partition-cut " + phase + " writes=verified");
          System.out.flush();
          Runtime.getRuntime().halt(code);
        }
      });
    });
    fail("TRANSACTION_UNEXPECTEDLY_RETURNED");
  }

  private void verifyRollback() {
    pending();
    assertEquals(List.of("start"), ledger.decisions());
    assertEquals(List.of(original.frameDigest().value()), ledger.frames());
    assertEquals(List.of(7L), ledger.leases());
    assertEquals(runs.lookup(actor, start).orElseThrow().state(), read(mapper.current(scope).getBytes(UTF_8), State.class));

    // 另用新请求验证接管门禁。中断的 move 请求必须仍不存在，禁止把拒绝误作原请求的结论。
    var denied = runs.execute(actor, blocked);
    assertEquals("QUERY_ORIGINAL_COMMIT", denied.result());
    assertEquals(List.of("blocked", "start"), ledger.decisions());
    pending();
  }

  private void verifyCommit() {
    var moved = runs.lookup(actor, move).orElseThrow();
    assertEquals("MOVE", moved.result());
    assertEquals("QUERY_ORIGINAL_COMMIT", runs.lookup(actor, blocked).orElseThrow().result());
    assertEquals(moved.state(), read(mapper.current(scope).getBytes(UTF_8), State.class));
    assertEquals(2, moved.state().revision());
    assertEquals(1, moved.state().grants().size());
    var grant = moved.state().grants().get(0);
    assertEquals(second, grant.worker());
    assertEquals(2, grant.epoch());
    assertNotEquals(old.permit(), grant.permit());
    assertTrue(grant.origin().pendingDelivery());
    var next = authority(grant, grant.origin());
    assertEquals(original, next.head());
    assertEquals(Map.of(id("in"), 10L), next.nextPositions());

    var committed = new Attempt(owner.head(), original, Map.of("in", 0L), Map.of("in", 10L), Outcome.COMMITTED);
    assertEquals(committed, partitions.original(scope, second, next, original).orElseThrow());
    assertEquals(committed, partitions.latest(scope, second, next).orElseThrow());
    assertFalse(mapper.pending(scope));
    assertEquals(List.of("blocked", "move", "start"), ledger.decisions());
    assertEquals(List.of(original.frameDigest().value()), ledger.frames());
    assertEquals(List.of(7L, 8L), ledger.leases());

    refused("FENCED_WRITER", () -> runs.reserve(scope, first, owner, () -> fail("OLD_WRITER_ADMITTED")));
    refused("FENCED_WRITER", () -> partitions.checkDelivery(scope, first, owner, 7, bindings));
    refused("DELIVERY_LEASE_DENIED", () -> partitions.checkDelivery(scope, second, next, 7, bindings));
    partitions.checkDelivery(scope, second, next, 8, bindings);
    System.out.printf("partition-verified revision=%d owner=%d seq=%d in=%d outcome=%s move=1 lease=8 writes=0%n",
        moved.state().revision(), grant.epoch(), next.head().commitSeq(), next.nextPositions().get(id("in")),
        committed.outcome());
  }

  private void settle() {
    partitions.settle(scope, first, owner, new Lookup(2, original, Outcome.COMMITTED));
    assertEquals(Outcome.COMMITTED, attempt().outcome());
    assertFalse(mapper.pending(scope));
  }

  private Authority advance() {
    var decision = runs.execute(actor, move);
    assertEquals("MOVE", decision.result());
    var grant = decision.state().grants().get(0);
    assertEquals(second, grant.worker());
    assertEquals(2, grant.epoch());
    assertNotEquals(old.permit(), grant.permit());
    assertTrue(grant.origin().pendingDelivery());
    assertEquals(original, grant.origin().head());
    assertEquals(Map.of("in", 10L), grant.origin().positions());
    return authority(grant, grant.origin());
  }

  private void takeOver() {
    pending();
    var denial = runs.lookup(actor, blocked).orElseThrow();
    assertEquals("QUERY_ORIGINAL_COMMIT", denial.result());
    settle();
    settle();
    refused("ATTEMPT_ALREADY_SETTLED", () ->
        partitions.settle(scope, first, owner, new Lookup(2, original, Outcome.NOT_COMMITTED)));
    // 原拒绝决定不可因事后结算而改写。新命令才能完成搬移。
    assertEquals(denial, runs.execute(actor, blocked));
    var next = advance();
    refused("DELIVERY_LEASE_DENIED", () -> partitions.checkDelivery(scope, second, next, 7, bindings));
    refused("DELIVERY_LEASE_DENIED", () -> partitions.issue(scope, next, new Lease(second, 7, boundary + 1000, bindings)));
    partitions.issue(scope, next, new Lease(second, 8, boundary + 1000, bindings));

    // 明确未提交保留原记录。新摘要可从相同前驱登记，原摘要不能复用或覆盖。
    var excluded = following(next, "excluded");
    var replacement = following(next, "replacement");
    partitions.register(scope, second, next, excluded);
    partitions.settle(scope, second, next, new Lookup(2, json.reference(excluded), Outcome.NOT_COMMITTED));
    refused("QUERY_ORIGINAL_COMMIT", () -> partitions.register(scope, second, next, excluded));
    partitions.register(scope, second, next, replacement);
    assertTrue(mapper.pending(scope));
  }

  private RuntimeCommit following(Authority before, String state) {
    long position = before.nextPositions().get(id("in"));
    return new RuntimeCommit(2, before.head(), before.ownerEpoch(), before.permitId(), before.head().commitSeq() + 1,
        List.of(new Input(id("in"), position, position + 1, digest("next"))), codec, digest(state),
        List.of(), List.of(), List.of());
  }

  private void readBack() {
    var moved = runs.lookup(actor, move).orElseThrow();
    assertEquals("MOVE", moved.result());
    var grant = moved.state().grants().get(0);
    var next = authority(grant, grant.origin());
    assertEquals(original, next.head());
    assertEquals(Map.of(id("in"), 10L), next.nextPositions());
    var excluded = json.reference(following(next, "excluded"));
    var replacement = json.reference(following(next, "replacement"));
    assertEquals(excluded.commitSeq(), replacement.commitSeq());
    assertNotEquals(excluded.frameDigest(), replacement.frameDigest());

    refused("FENCED_WRITER", () -> partitions.register(scope, first, owner, firstFrame(old)));
    refused("FENCED_WRITER", () -> partitions.original(scope, first, owner, original));
    refused("FENCED_WRITER", () -> partitions.settle(scope, first, owner, new Lookup(2, original, Outcome.COMMITTED)));
    refused("FENCED_WRITER", () -> partitions.checkDelivery(scope, first, owner, 7, bindings));
    refused("FENCED_WRITER", () -> partitions.issue(scope, owner, new Lease(first, 9, boundary + 1000, bindings)));
    refused("DELIVERY_LEASE_DENIED", () -> partitions.checkDelivery(scope, second, next, 7, bindings));
    partitions.checkDelivery(scope, second, next, 8, bindings);

    var unknown = new Attempt(original, replacement, Map.of("in", 10L), Map.of("in", 11L), Outcome.UNKNOWN);
    assertEquals(unknown, partitions.latest(scope, second, next).orElseThrow());
    assertEquals(unknown, partitions.original(scope, second, next, replacement).orElseThrow());
    refused("ATTEMPT_MISMATCH", () ->
        partitions.settle(scope, second, next, new Lookup(2, excluded, Outcome.COMMITTED)));
    assertEquals(unknown, partitions.latest(scope, second, next).orElseThrow());
    assertTrue(mapper.pending(scope));

    partitions.settle(scope, second, next, new Lookup(2, replacement, Outcome.COMMITTED));
    // 较大位置能通过许可起点检查，但不能取代真实已提交前沿。
    var wrong = new Authority(replacement, grant.epoch(), grant.permit(), Map.of(id("in"), 12L), codec, null);
    var skipped = following(wrong, "gap");
    refused("COMPUTE_HEAD_MISMATCH", () -> partitions.register(scope, second, wrong, skipped));
    assertTrue(partitions.original(scope, second, next, json.reference(skipped)).isEmpty());
    assertFalse(mapper.pending(scope));
    assertEquals(Outcome.COMMITTED, partitions.original(scope, second, next, original).orElseThrow().outcome());
    assertEquals(Outcome.NOT_COMMITTED, partitions.original(scope, second, next, excluded).orElseThrow().outcome());
    var head = new Attempt(original, replacement, Map.of("in", 10L), Map.of("in", 11L), Outcome.COMMITTED);
    assertEquals(head, partitions.latest(scope, second, next).orElseThrow());
  }
}
