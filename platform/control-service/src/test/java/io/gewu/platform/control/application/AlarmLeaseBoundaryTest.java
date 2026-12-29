package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.json.RuntimeJsonCodec;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 复用原受管运行样本，验证通用控制事务和固定会话，绝不把样本当成获准的告警图。
 * Spring 负责 REQUIRED 传播，测试资源只在内存保存快照，不证明 InnoDB 行锁或机器故障。
 */
class AlarmLeaseBoundaryTest extends ManagedRunSample {
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
  private final ManagedRunHost.Policy policy = new ManagedRunHost.Policy("tenant", "org", scope.space().value(),
      "service", actor.value(), scope.rules().value(), scope.run().value(), 5000, Set.of(START, REVOKE));
  private final ManagedRunHost host = new ManagedRunHost(() -> new ManagedRunHost.Policy[]{policy}, clock);
  private final List<String> order = new ArrayList<>();
  private final Resource resource = new Resource();
  private final TransactionTemplate tx = new TransactionTemplate(resource);
  private final ManagedRunLifecycle runs = new ManagedRunLifecycle(mapper, tx, host);
  private final PartitionAuthority partitions = new PartitionAuthority(runs, mapper, clock);
  private final Map<String, String> decisions = new HashMap<>();
  private String state = ControlJson.write(State.empty());
  private String lease;
  private String attempt;
  private String marker;
  private String partition;
  private Authority owner;
  private Command start;
  private AutoCloseable session;

  AlarmLeaseBoundaryTest() throws Exception { super(); }

  /** 模拟同一事务中的计算行、租约行与新增头行。异常时按最外层事务快照整体恢复。 */
  private final class Resource extends AbstractPlatformTransactionManager {
    private boolean active;
    private String oldLease;
    private String oldAttempt;
    private String oldMarker;

    @Override protected Object doGetTransaction() { return this; }
    @Override protected boolean isExistingTransaction(Object transaction) { return active; }
    @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
      assertFalse(active);
      active = true;
      oldLease = lease;
      oldAttempt = attempt;
      oldMarker = marker;
    }
    @Override protected void doCommit(DefaultTransactionStatus status) { active = false; }
    @Override protected void doRollback(DefaultTransactionStatus status) {
      lease = oldLease;
      attempt = oldAttempt;
      marker = oldMarker;
      active = false;
    }
  }

  private void locked(String name) {
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    order.add(name);
  }

  @BeforeEach void attach() throws Exception {
    when(mapper.lock(scope)).thenAnswer(call -> {
      locked("run");
      return state;
    });
    when(mapper.replace(eq(scope), anyString())).thenAnswer(call -> {
      state = call.getArgument(1);
      return 1;
    });
    when(mapper.decision(eq(scope), anyString())).thenAnswer(call -> decisions.get(call.getArgument(1)));
    doAnswer(call -> {
      assertNull(decisions.put(call.getArgument(1), call.getArgument(3)));
      return null;
    }).when(mapper).record(eq(scope), anyString(), nullable(String.class), anyString());
    when(mapper.latest(anyString())).thenAnswer(call -> {
      locked("compute");
      return attempt;
    });
    doAnswer(call -> {
      locked("register");
      partition = call.getArgument(1);
      attempt = call.getArgument(3);
      return null;
    }).when(mapper).register(eq(scope), anyString(), anyString(), anyString());
    when(mapper.lease(anyString())).thenAnswer(call -> {
      locked("lease");
      if (partition != null) assertEquals(partition, call.getArgument(0, String.class));
      return lease;
    });
    doAnswer(call -> {
      locked("issue");
      lease = call.getArgument(2);
      return null;
    }).when(mapper).issue(anyString(), anyLong(), anyString());

    start = cmd("original-start", 0, START, "v1", 1);
    try (var prepared = host.prepare(actor, start, evidence(start, State.empty()), () -> true)) {
      var decision = runs.execute(actor, start);
      assertEquals("START", decision.result());
      var grant = decision.state().grants().get(0);
      owner = authority(grant, grant.origin());
    }
    session = host.attach(first, owner.head().partition(), () -> true);
    order.clear();
  }

  @AfterEach void detach() throws Exception {
    if (session != null) session.close();
  }

  private void issue(long epoch) {
    partitions.issue(scope, owner, new PartitionAuthority.Lease(first, epoch, 4000, digest("binding")));
  }

  private void delivery(long epoch) {
    partitions.checkDelivery(scope, first, owner, epoch, digest("binding"));
  }

  @Test void sameComputePermitDoesNotAuthorizeAnOldDeliveryEpoch() throws Exception {
    issue(7);
    delivery(7);
    var issued = owner;
    issue(8);
    assertEquals(issued, owner);
    // 单独的计算门禁仍能通过。不能将上次核租的结果带入后一个事务。
    runs.reserve(scope, first, owner, () -> locked("compute-only"));
    assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class, () -> delivery(7)).getMessage());
    assertThrows(Refused.class, () -> issue(8));
    assertThrows(Refused.class, () -> partitions.checkDelivery(scope, first, owner, 8, digest("other")));
    assertThrows(Refused.class, () -> partitions.checkDelivery(scope, second, owner, 8, digest("binding")));
    delivery(8);
    session.close();
    session = null;
    assertEquals("WORKER_SESSION_DENIED", assertThrows(Refused.class, () -> delivery(8)).getMessage());
  }

  @Test void firstLeaseAndEmptyHeadMustRollBackWithOuterTransaction() {
    tx.executeWithoutResult(status -> {
      assertTrue(partitions.latest(scope, first, owner).isEmpty());
      issue(7);
      runs.reserve(scope, first, owner, () -> {
        locked("head");
        marker = "empty";
      });
      assertNotNull(lease);
      assertNotNull(marker);
      status.setRollbackOnly();
    });
    assertEquals(List.of("run", "compute", "run", "lease", "issue", "run", "head"), order);
    assertNull(marker);
    assertNull(lease);
    assertThrows(Refused.class, () -> delivery(7));
  }

  private RuntimeCommit candidate() {
    var input = new Input(id("in"), 0, 1, digest("test-input"));
    return new RuntimeCommit(2, owner.head(), owner.ownerEpoch(), owner.permitId(), 1,
        List.of(input), owner.stateFormat(), digest("test-state"), List.of(), List.of(), List.of());
  }

  @Test void rolledBackLeaseReplacementCannotPublishItsChange() {
    issue(7);
    marker = "original-unknown";
    var previous = lease;
    var published = new ArrayList<String>();
    order.clear();
    tx.executeWithoutResult(status -> {
      assertTrue(partitions.latest(scope, first, owner).isEmpty());
      issue(8);
      runs.reserve(scope, first, owner, () -> {
        locked("head");
        locked("detail");
        // 这里只观察外层事务的可见性，不创建回执。租约换代不得改变旧尝试的结论。
        marker = "new-lease-original-unknown";
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCommit() { published.add(marker); }
        });
      });
      assertNotEquals(previous, lease);
      assertTrue(published.isEmpty());
      status.setRollbackOnly();
    });
    assertEquals(List.of("run", "compute", "run", "lease", "issue", "run", "head", "detail"), order);
    assertTrue(published.isEmpty());
    assertEquals("original-unknown", marker);
    assertEquals(previous, lease);
    delivery(7);
    assertThrows(Refused.class, () -> delivery(8));
  }

  @Test void registrationAndCandidateMustRollBackWithOuterTransaction() {
    issue(7);
    marker = "empty";
    var before = lease;
    order.clear();
    var frame = candidate();
    // 已有操作会各自重入运行锁，外层事务从第一次锁定起不能释放。头行仅为测试占位。
    tx.executeWithoutResult(status -> {
      partitions.register(scope, first, owner, frame);
      delivery(7);
      runs.reserve(scope, first, owner, () -> {
        locked("head");
        marker = "candidate";
      });
      assertNotNull(attempt);
      assertNotNull(lease);
      assertNotNull(marker);
      status.setRollbackOnly();
    });
    assertEquals(List.of("run", "compute", "register", "run", "lease", "run", "head"), order);
    assertEquals("empty", marker);
    assertNull(attempt);
    assertEquals(before, lease);
    assertTrue(partitions.latest(scope, first, owner).isEmpty());
    delivery(7);
  }

  @Test void anUnknownOriginalCanBeReadButNotRegisteredAgain() {
    var frame = candidate();
    var ref = new RuntimeJsonCodec().reference(frame);
    partitions.register(scope, first, owner, frame);
    when(mapper.original(partition, ref.frameDigest().value())).thenReturn(attempt);
    var original = partitions.original(scope, first, owner, ref).orElseThrow();
    assertEquals(Outcome.UNKNOWN, original.outcome());
    assertEquals(ref, original.candidate());
    assertEquals(original, partitions.latest(scope, first, owner).orElseThrow());
    assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(Refused.class,
        () -> partitions.register(scope, first, owner, frame)).getMessage());
    assertEquals(original, partitions.original(scope, first, owner, ref).orElseThrow());
    org.mockito.Mockito.verify(mapper, times(1))
        .register(eq(scope), eq(partition), eq(ref.frameDigest().value()), anyString());
    org.mockito.Mockito.verify(mapper, never()).settle(anyString(), anyString(), anyString(), anyString());
  }

  @Test void repeatedStartAndOriginalLookupNeverIssueOrAdvanceDelivery() {
    issue(7);
    var before = lease;
    var auth = mock(RunPreparationAuthority.class);
    var token = UUID.randomUUID().toString();
    var space = scope.space().value();
    when(auth.authorizeObservation(token, space)).thenReturn(
        new SampleObservation.Viewer("tenant", "org", space, actor.value(), "service", 4000));
    when(auth.authorize(token, space)).thenReturn(
        new RunStart.Actor("tenant", "org", space, actor.value(), "service", 4000));
    var service = new ManagedRunCommands(auth, host, runs, mapper, clock);
    var confirmation = new ManagedRunCommands.Confirmation("0", START, "v1", start.fingerprint().value(), true);
    clearInvocations(mapper);
    var original = service.lookup(token, scope, start.request());
    assertEquals("START", original.result());
    assertEquals(original, service.execute(token, scope, start.request(), confirmation));
    assertEquals(original, service.lookup(token, scope, start.request()));
    assertEquals("COMMAND_NOT_OBSERVED", assertThrows(RunStartException.class,
        () -> service.lookup(token, scope, id("other"))).code());
    assertThrows(Refused.class, () -> service.execute(token, scope, start.request(),
        new ManagedRunCommands.Confirmation("0", START, "v2", start.fingerprint().value(), true)));
    when(auth.authorizeObservation(token, space)).thenReturn(
        new SampleObservation.Viewer("other", "org", space, actor.value(), "service", 4000));
    assertThrows(SecurityException.class, () -> service.lookup(token, scope, start.request()));
    assertEquals(before, lease);
    assertEquals(1, decisions.size());
    org.mockito.Mockito.verify(mapper, never()).issue(anyString(), anyLong(), anyString());
    org.mockito.Mockito.verify(mapper, never()).record(any(), anyString(), nullable(String.class), anyString());
    org.mockito.Mockito.verify(mapper, never()).replace(any(), anyString());
    org.mockito.Mockito.verify(mapper, never()).register(any(), anyString(), anyString(), anyString());
    org.mockito.Mockito.verify(mapper, never()).settle(anyString(), anyString(), anyString(), anyString());
  }
}
