package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.write;
import static io.gewu.platform.control.domain.RunTransfer.Operation.START;
import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.commit.DeliveryJournal;
import io.gewu.platform.worker.commit.RuntimeAccess;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import java.time.Clock;
import java.util.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 测试宿主直接接入控制应用层。准备回执和切换时机由夹具提供，分区和租约校验每次都走控制库。 */
public final class DeliveryLeaseProbe extends ManagedRunSample implements RuntimeAccess.Control {
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final PartitionRestartMysqlProbe.Ledger ledger;
  private final Receipt receipt;
  private final long expires = System.currentTimeMillis() + 300_000;
  public final Authority origin;
  public final RuntimeCommit frame;
  public final DeliveryJournal.Binding binding;
  public final PackageDigest bindings;
  public final RuntimeAccess access;
  private volatile boolean proofReturning;
  private int checks;

  public static HikariDataSource pool() {
    return ManagedRunMysqlProbe.openPool();
  }

  public DeliveryLeaseProbe(HikariDataSource pool, boolean initialize) throws Exception {
    var sql = new SqlSessionTemplate(ControlPersistence.sessions(pool));
    var mapper = sql.getMapper(RunTransferMapper.class);
    ledger = sql.getMapper(PartitionRestartMysqlProbe.Ledger.class);
    runs = new ManagedRunLifecycle(mapper, new TransactionTemplate(new DataSourceTransactionManager(pool)), this);
    partitions = new PartitionAuthority(runs, mapper, Clock.systemUTC());
    var start = cmd("start", 0, START, "v1", 1);
    if (initialize) {
      assertNull(mapper.current(scope));
      assertTrue(ledger.leases().isEmpty());
      assertEquals("START", runs.execute(actor, start).result());
    }

    var grant = runs.lookup(actor, start).orElseThrow().state().grants().get(0);
    assertEquals(first, grant.worker());
    origin = authority(grant, grant.origin());
    frame = PartitionRestartSample.firstFrame(grant);
    var result = frame.calculations().get(0).results().get(0);
    var target = result.targets().get(0);
    binding = new DeliveryJournal.Binding(origin.head().partition(), result.nodeId(), result.portId(),
        target.targetId(), target.bindingVersion());
    // 沿用 WorkerTransferProbe 的单目标绑定，实际运行的固定计划和认证链不在本探针内。
    bindings = digest(write(binding));
    receipt = new Receipt(start.request().value(), first.workerId(), first.sessionId(), scope.run().value(),
        start.fingerprint().value(), Receipt.OPERATORS_PREPARED);
    access = new RuntimeAccess(receipt, origin, this);
    if (initialize) {
      issue(origin, 7);
      assertEquals(List.of(7L), ledger.leases());
    } else {
      assertEquals(List.of(7L, 8L), ledger.leases());
    }
  }

  private void issue(Authority owner, long epoch) {
    // 签发须独立提交，不能借当前事务内可见性通过复核。
    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
    partitions.issue(scope, owner, new PartitionAuthority.Lease(first, epoch, expires, bindings));
  }

  private static Attempt convert(PartitionAuthority.Attempt row) {
    return new Attempt(row.before(), row.candidate(), row.beforePositions(), row.afterPositions(), row.outcome());
  }

  @Override public void check(Receipt actual, Authority owner) {
    assertEquals(receipt, actual);
    runs.requireCurrent(scope, first, owner);
  }

  @Override public void register(Receipt actual, Authority owner, RuntimeCommit candidate) {
    assertEquals(receipt, actual);
    partitions.register(scope, first, owner, candidate);
  }

  @Override public void settle(Receipt actual, Authority owner, Lookup proof) {
    assertEquals(receipt, actual);
    partitions.settle(scope, first, owner, proof);
  }

  @Override public Optional<Attempt> latest(Receipt actual, Authority owner) {
    assertEquals(receipt, actual);
    return partitions.latest(scope, first, owner).map(DeliveryLeaseProbe::convert);
  }

  @Override public Optional<Attempt> original(Receipt actual, Authority owner, Boundary candidate) {
    assertEquals(receipt, actual);
    return partitions.original(scope, first, owner, candidate).map(DeliveryLeaseProbe::convert);
  }

  public void verifyCommit(Authority owner) {
    var expected = new Attempt(origin.head(), owner.head(), Map.of("in", 0L), Map.of("in", 10L), Outcome.COMMITTED);
    assertEquals(expected, original(receipt, owner, owner.head()).orElseThrow());
    assertEquals(expected, latest(receipt, owner).orElseThrow());
    assertEquals(List.of(owner.head().frameDigest().value()), ledger.frames());
    var epochs = ledger.leases();
    System.out.println("lease mysql owner=" + owner.ownerEpoch() + " frame=" + owner.head().frameDigest().value()
        + " bindings=" + bindings.value() + " count=" + epochs.size() + " latest=" + epochs.get(epochs.size() - 1));
  }

  /** 仅首个有效 GET 触发。旧写者追加前仍持权，发送至 Kafka 后的提交前复核才发生换代。 */
  public void armRotation() { proofReturning = true; }

  // 同 RuntimeControlClient，PartitionAuthority.checkDelivery 在同一事务内复核当前计算许可和租约。
  @Override public boolean deliveryChecksCurrent() { return true; }

  @Override public void checkDelivery(Receipt actual, Authority owner, long epoch, PackageDigest requested) {
    assertEquals(receipt, actual);
    if (proofReturning && epoch == 7 && ++checks == 2) {
      proofReturning = false;
      issue(owner, 8);
    }
    partitions.checkDelivery(scope, first, owner, epoch, requested);
  }

  public void verifyRotation(Authority owner) {
    assertEquals(2, checks);
    assertEquals(List.of(7L, 8L), ledger.leases());
    // 同一计算许可仍有效。拒绝旧代只能来自独立的交付租约校验。
    check(receipt, owner);
    partitions.checkDelivery(scope, first, owner, 8, bindings);
    PartitionRestartSample.refused("DELIVERY_LEASE_DENIED",
        () -> partitions.checkDelivery(scope, first, owner, 7, bindings));
    assertTrue(System.currentTimeMillis() < expires, "LEASE_EXPIRED_DURING_ROTATION");
  }
}
