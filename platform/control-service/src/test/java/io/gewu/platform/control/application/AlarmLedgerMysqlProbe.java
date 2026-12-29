package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.AlarmMysqlSample.proof;
import static io.gewu.platform.control.application.ManagedRunSample.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.contracts.RuntimeCommit.Outcome.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.PartitionAuthority.Attempt;
import io.gewu.platform.control.application.PartitionAuthority.Lease;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunTransfer;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.AlarmChannel;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.*;

/** 只在独占的 V046～V048 临时库执行。另一个连接池与线程只旁读，不能提供或重建会话见证。 */
final class AlarmLedgerMysqlProbe {
  record Intent(String frameDigest, String outcome, String attemptBody) {}
  record StoredLease(long leaseEpoch, String leaseBody) {}
  interface Rows {
    String available(@Param("scope") RunTransfer.Scope scope);
    List<Intent> attempts(@Param("partition") String partition);
    List<StoredLease> leases(@Param("partition") String partition);
    List<AlarmEntry> entries(@Param("partition") String partition);
    int hide(@Param("partition") String partition, @Param("entry") long entry, @Param("hidden") String hidden);
  }

  /** 即使最终字节相同，原号查证也不能发出幂等更新。 */
  @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
  public static final class Guard implements Interceptor {
    boolean reading;
    @Override public Object intercept(Invocation invocation) throws Throwable {
      if (reading) throw new AssertionError("WRITE_DURING_LOOKUP");
      return invocation.proceed();
    }
  }

  private record Database(TransactionTemplate tx, RunTransferMapper mapper, Rows rows) {
    static Database connect(HikariDataSource pool, Guard guard) throws Exception {
      var factory = ControlPersistence.sessions(pool);
      factory.getConfiguration().addInterceptor(guard);
      var sql = new SqlSessionTemplate(factory);
      return new Database(new TransactionTemplate(new DataSourceTransactionManager(pool)),
          sql.getMapper(RunTransferMapper.class), sql.getMapper(Rows.class));
    }
  }

  private record Snapshot(String state, String decision, List<Intent> attempts,
                          List<StoredLease> leases, List<AlarmEntry> entries) {}
  private record Batch(RuntimeCommit frame, Outcome outcome) {
    Attempt intent() {
      var before = frame.predecessor();
      return new Attempt(before, proof(frame, outcome).requested(), Map.of("input", before.commitSeq()),
          Map.of("input", frame.commitSeq()), outcome);
    }
  }
  private static final class ReplyLost extends RuntimeException {}

  private final AlarmMysqlSample sample = new AlarmMysqlSample();
  private final Guard guard = new Guard();
  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final Database writer;
  private final Database reader;
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final AlarmDeliveryLedger ledger;
  private AlarmChannel.Start start;
  private Authority owner;
  private String key;

  private AlarmLedgerMysqlProbe(HikariDataSource primary, HikariDataSource observer) throws Exception {
    writer = Database.connect(primary, guard);
    reader = Database.connect(observer, new Guard());
    runs = new ManagedRunLifecycle(writer.mapper(), writer.tx(), sample.host);
    partitions = new PartitionAuthority(runs, writer.mapper(), Clock.systemUTC());
    ledger = partitions.alarmLedger();
  }

  private Snapshot snapshot(Database db) {
    return new Snapshot(db.mapper().current(sample.run), db.mapper().decision(sample.run, sample.request.value()),
        db.rows().attempts(key), db.rows().leases(key), db.rows().entries(key));
  }

  /** 先一致性读，再用 SKIP LOCKED 验证运行行是否仍被外层事务独占。超时始终算失败。 */
  private Snapshot outside(boolean locked) {
    var read = executor.submit(() -> reader.tx().execute(status -> {
      var saved = snapshot(reader);
      assertEquals(locked ? null : sample.run.run().value(), reader.rows().available(sample.run));
      return saved;
    }));
    try {
      return read.get(30, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new AssertionError(failure);
    }
  }

  private void initialize() {
    assertNull(writer.mapper().current(sample.run));
    var rolled = writer.tx().execute(status -> {
      status.setRollbackOnly();
      return runs.execute(actor, sample.command, ledger);
    });
    assertNull(reader.mapper().current(sample.run));
    assertNull(reader.mapper().decision(sample.run, sample.request.value()));
    var discarded = sample.channel(rolled);
    denied("ALARM_LEDGER_UNPROVEN", () -> ledger.issue(discarded, sample.approval, sample.policy));

    var decision = runs.execute(actor, sample.command, ledger);
    start = sample.channel(decision);
    owner = start.deliveryWriter().authority();
    key = PartitionAuthority.key(owner.head().partition());
    var saved = outside(false);
    assertEquals(decision, read(saved.decision().getBytes(UTF_8), RunTransfer.Decision.class));
    assertEquals(decision.state(), read(saved.state().getBytes(UTF_8), RunTransfer.State.class));
    assertTrue(saved.leases().isEmpty() && saved.attempts().isEmpty() && saved.entries().isEmpty());

    // 重复 START 只能返回原决定。即使库中存在决定，另一个空会话也不应取得见证。
    var other = partitions.alarmLedger();
    assertEquals(decision, runs.execute(actor, sample.command, other));
    denied("ALARM_LEDGER_UNPROVEN", () -> other.issue(start, sample.approval, sample.policy));
    assertEquals(saved, outside(false));
    System.out.println("alarm fresh-start rollback=empty replay=unproven");
  }

  private static void denied(String reason, Runnable call) {
    assertEquals(reason, assertThrows(RunTransfer.Refused.class, call::run).getMessage());
  }

  /** 一份原件同时与 SQL 的独立列、原意向、回调正文、业务键和正式顺序核对。 */
  private void verify(Snapshot saved, int revision, long epoch, Batch... batches) {
    assertEquals(epoch, saved.leases().size());
    for (int i = 0; i < saved.leases().size(); i++) {
      var expected = new Lease(first, i + 1L, start.until(), start.digest());
      assertEquals(new StoredLease(i + 1L, write(expected)), saved.leases().get(i));
    }
    assertEquals(batches.length, saved.attempts().size());

    int physical = 0;
    long sequence = 0;
    var prefix = owner.head().frameDigest();
    for (int n = 0; n < batches.length; n++) {
      var batch = batches[n];
      var intent = batch.intent();
      var ref = intent.candidate().frameDigest().value();
      assertEquals(new Intent(ref, batch.outcome().name(), write(intent)), saved.attempts().get(n));
      var calc = batch.frame().calculations().get(0);
      for (int i = 0; i < calc.results().size(); i++) {
        var row = saved.entries().get(++physical);
        var output = calc.results().get(i);
        var target = output.targets().get(0);
        var outputId = RuntimeIdentities.outputId(owner.head().partition(), calc.key(), output);
        var body = new Body(intent.candidate(), 0, i, calc.key(), calc.sampleGroupId(), calc.triggerId(),
            output, outputId, RuntimeIdentities.effectId(outputId, target));
        boolean accepted = batch.outcome() == COMMITTED;
        boolean pending = batch.outcome() == UNKNOWN;
        var expected = new AlarmEntry(physical, ref, i, pending ? "CANDIDATE" : accepted ? "COMMITTED" : "EXCLUDED",
            pending ? 1 : 2, accepted ? ++sequence : null, accepted ? target.payloadRef().value() : null,
            accepted ? digest(output.resultKey().value()).value() : null, write(body));
        assertEquals(expected, row);
        prefix = digest(prefix.value() + write(expected));
      }
    }
    assertEquals(physical + 1, saved.entries().size());

    // 由样本逐行推算前缀，只与落库账本头比较，不向会话注入任何见证。
    var latest = batches.length == 0 ? null : batches[batches.length - 1].intent();
    var header = new Header(sample.command, sample.approval.delivery(), new PackageDigest(sample.approval.snapshotDigest()),
        owner.head(), new Lease(first, epoch, start.until(), start.digest()), latest, new Prefix(physical, sequence, prefix));
    assertEquals(new AlarmEntry(0, null, null, "HEAD", revision, null, null, null, write(header)),
        saved.entries().get(0));
  }

  private record Header(RunTransfer.Command command, AlarmDispatch.DeliveryApproval approval, PackageDigest snapshot,
                        Boundary origin, Lease lease, Attempt latest, Prefix prefix) {}
  private record Prefix(long entries, long committed, PackageDigest digest) {}
  private record Body(Boundary frame, int calculation, int result, BusinessKey key,
                      Identity sample, Identity trigger, Result output, Identity outputId, Identity effectId) {}

  /** 从原号和当前调用入口读回；数据库头、正式顺序、未决项及写入次数都必须不变。 */
  private void observe(int revision, long epoch, Batch... batches) {
    var before = outside(false);
    verify(before, revision, epoch, batches);
    var last = batches.length == 0 ? null : batches[batches.length - 1].intent();
    var compute = last == null ? owner.head() : last.outcome() == COMMITTED ? last.candidate() : last.before();
    long formal = before.entries().stream().filter(row -> row.deliverySeq() != null).count();
    int pending = (int) before.entries().stream().filter(row -> "CANDIDATE".equals(row.entryState())).count();
    var expected = new AlarmDeliveryLedger.Observation(sample.request, compute, last, epoch, revision, pending, formal);
    guard.reading = true;
    try {
      denied("DELIVERY_LEASE_DENIED", () -> ledger.inspect(start, id("other-request")));
      assertEquals(expected, ledger.inspect(start, sample.request));
      assertEquals(last, ledger.lookup(start, owner, null));
      for (var batch : batches)
        assertEquals(batch.intent(), ledger.lookup(start, owner, batch.intent().candidate()));
      if (last != null && last.outcome() == COMMITTED && epoch == 1)
        ledger.settle(start, owner, new Lookup(2, last.candidate(), COMMITTED));
      assertEquals(expected, ledger.inspect(start, sample.request));
    } finally {
      guard.reading = false;
    }
    assertEquals(before, outside(false));
    System.out.printf("alarm revision=%d lease=%d compute=%d attempts=%d rows=%d candidates=%d formal=%d reads=unchanged%n",
        revision, epoch, compute.commitSeq(), batches.length, before.entries().size() - 1, pending, formal);
  }

  /** 同一操作先强制回滚，再真实提交。前一见证必须仍可用，首次签租则由第二次成功证明仍为空。 */
  private void change(String stage, Runnable mutation, int revision, long epoch, Batch... batches) {
    var before = outside(false);
    var trial = writer.tx().execute(status -> {
      assertTrue(status.isNewTransaction());
      status.setRollbackOnly();
      mutation.run();
      var inside = snapshot(writer);
      verify(inside, revision, epoch, batches);
      assertEquals(before, outside(true));
      return inside;
    });
    assertEquals(before, outside(false));
    if (revision > 1) assertEquals(revision - 1, ledger.inspect(start, sample.request).revision());

    Runnable commit = () -> writer.tx().executeWithoutResult(status -> {
      assertTrue(status.isNewTransaction());
      mutation.run();
      assertEquals(trial, snapshot(writer));
      assertEquals(before, outside(true));
      if ("commit".equals(stage)) {
        // 排在账本见证之后，模拟最外层已提交、调用者未收到结果。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCommit() { throw new ReplyLost(); }
        });
      }
    });
    if ("commit".equals(stage)) assertThrows(ReplyLost.class, commit::run);
    else commit.run();
    assertEquals(trial, outside(false));
    System.out.println("alarm stage=" + stage + " lock=held rollback=unchanged committed=verified");
    observe(revision, epoch, batches);
  }

  /** 只在持有本次运行锁且必回滚的事务中移走指定行，不删除、不用外部副本补头。 */
  private void missing(long entry, Authority current, Boundary pending, String code) {
    var before = outside(false);
    writer.tx().executeWithoutResult(status -> {
      status.setRollbackOnly();
      runs.requireCurrent(sample.run, first, current);
      assertEquals(1, writer.rows().hide(key, entry, digest("missing").value()));
      denied(code, () -> ledger.lookup(start, current, pending));
      denied(code, () -> ledger.inspect(start, sample.request));
      // 在换租之前查缺，避免先被旧租约拒绝从而遮住原件校验。
      denied(code, () -> ledger.settle(start, current, new Lookup(2, pending, COMMITTED)));
      assertEquals(before, outside(true));
    });
    assertEquals(before, outside(false));
    System.out.println("alarm hidden=" + entry + " refused=" + code + " rollback=unchanged");
  }

  private void exercise() {
    change("issue", () -> ledger.issue(start, sample.approval, sample.policy), 1, 1);

    // 排除首候选后，同一前驱的异摘要可以重新登记，正式序号仍须从 1 开始。
    var rejected = sample.frame(owner, 1, "excluded");
    change("register", () -> ledger.register(start, owner, rejected), 2, 1, new Batch(rejected, UNKNOWN));
    var excluded = new Batch(rejected, NOT_COMMITTED);
    change("exclude", () -> ledger.settle(start, owner, proof(rejected, NOT_COMMITTED)), 3, 1, excluded);

    var frame = sample.frame(owner, 129, "current");
    change("pages", () -> ledger.register(start, owner, frame), 4, 1, excluded, new Batch(frame, UNKNOWN));
    var accepted = new Batch(frame, COMMITTED);
    change("commit", () -> ledger.settle(start, owner, proof(frame, COMMITTED)), 5, 1, excluded, accepted);

    var current = new Authority(accepted.intent().candidate(), owner.ownerEpoch(), owner.permitId(),
        Map.of(id("input"), 1L), owner.stateFormat(), null);
    var next = sample.frame(current, 1, "pending");
    var pending = new Batch(next, UNKNOWN);
    change("pending", () -> ledger.register(start, current, next), 6, 1, excluded, accepted, pending);
    missing(0, current, pending.intent().candidate(), "ALARM_LEDGER_UNPROVEN");
    missing(129, current, pending.intent().candidate(), "ALARM_DETAIL_MISMATCH");
    missing(131, current, pending.intent().candidate(), "ALARM_DETAIL_MISMATCH");
    observe(6, 1, excluded, accepted, pending);

    change("rotate", () -> ledger.rotate(start, current, 2), 7, 2, excluded, accepted, pending);
    var before = outside(false);
    runs.requireCurrent(sample.run, first, current);
    partitions.checkDelivery(sample.run, first, current, 2, start.digest());
    denied("DELIVERY_LEASE_DENIED", () -> ledger.check(start, current));
    for (var result : List.of(COMMITTED, NOT_COMMITTED))
      denied("DELIVERY_LEASE_DENIED", () -> ledger.settle(start, current, proof(next, result)));
    denied("DELIVERY_LEASE_DENIED", () -> ledger.rotate(start, current, 3));
    assertEquals(before, outside(false));

    System.out.println("alarm old-lease=denied outcomes=both pending=retained");
    observe(7, 2, excluded, accepted, pending);
  }

  public static void main(String[] args) throws Exception {
    try (var primary = ManagedRunMysqlProbe.openPool(); var observer = ManagedRunMysqlProbe.openPool()) {
      var probe = new AlarmLedgerMysqlProbe(primary, observer);
      try (var prepared = probe.sample.prepare()) {
        probe.initialize();
        try (var session = probe.sample.host.attach(first, probe.owner.head().partition(), () -> true)) {
          probe.exercise();
        }
      } finally {
        probe.executor.shutdownNow();
        assertTrue(probe.executor.awaitTermination(30, TimeUnit.SECONDS));
      }
    }
    System.out.println("alarm verified");
  }
}
