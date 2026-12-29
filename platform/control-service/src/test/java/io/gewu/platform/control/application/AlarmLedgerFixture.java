package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.RunTransfer.Decision;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import static io.gewu.platform.control.application.ManagedRunSample.codec;
import static io.gewu.platform.control.application.ManagedRunSample.digest;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static io.gewu.platform.control.application.ManagedRunSample.sdk;
import static io.gewu.platform.control.application.ManagedRunSample.zip;
import static io.gewu.platform.control.client.ControlJson.write;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只提供事务内存资源与控制协议向量。没有目录、现场进度、日志提交或目标实收证明。 */
class AlarmLedgerFixture {
  final Scope scope = new Scope(id("plant"), AlarmPlan.RULE, id("operation"));
  final Identity request = id("original"), operator = id("worker-user");
  final IdentityProof worker = new IdentityProof("worker", "session", digest("sdk").value());
  final ManagedRunHost.Policy policy = new ManagedRunHost.Policy("tenant", "org", "plant", "service",
      operator.value(), AlarmPlan.RULE.value(), "operation", Long.MAX_VALUE, Set.of(Operation.START));
  final ExecutionPlan.HttpReceipt target = new ExecutionPlan.HttpReceipt(id("http"), new Revision("1"), digest("res"));
  final AlarmChannel.Delivery binding = new AlarmChannel.Delivery(request.value(), "graph", "1", id("U01"),
      target, digest("endpoint"));
  final AlarmChannel.Start start = command(true);
  final Authority owner = start.deliveryWriter().authority();
  final String key = PartitionAuthority.key(owner.head().partition());
  final AlarmDispatch.Approval approval = new AlarmDispatch.Approval("plant", "operation",
      start.storage().planFingerprint(), digest("snapshot").value(), "raw-id", 1, Map.of("D1", "issuer"),
      start.marks(), Long.MAX_VALUE, new AlarmDispatch.DeliveryApproval("tenant", "org", "service",
          operator.value(), binding));

  final RunTransferMapper db = mock(RunTransferMapper.class);
  final TransactionTemplate tx = new TransactionTemplate(new Memory());
  final Clock clock = Clock.systemUTC();
  final ManagedRunHost host = new ManagedRunHost(() -> new ManagedRunHost.Policy[]{policy}, clock);
  final ManagedRunLifecycle runs = new ManagedRunLifecycle(db, tx, host);
  final PartitionAuthority partitions = new PartitionAuthority(runs, db, clock);
  final AlarmDeliveryLedger ledger = partitions.alarmLedger();
  final List<String> locks = new ArrayList<>();
  final NavigableMap<Long, AlarmEntry> rows = new TreeMap<>();
  final Map<String, String> attempts = new LinkedHashMap<>();
  String lease;
  String last;
  Decision decision;
  boolean failReplace;
  boolean live = true;
  private AutoCloseable session;

  AlarmChannel.Start command(boolean bound) {
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var name : AlarmPlan.IDS) {
      var part = new Slot(id(name), id("p0")).at(scope, id("v1"));
      int index = writers.size();
      writers.add(new SamplingChannel.Writer(new Boundary(part, 0, 0, digest(name)), 3, id("permit-" + name),
          codec, index, bound && index == 2 ? 7 : 0));
    }
    var storage = new SamplingChannel.Storage("plant", "run", digest("plan").value(), "cluster",
        "raw", 0, 0, "journal", "log", 15000, null, 32, 16777216);
    var receipt = new WorkerPreparation.Receipt("command", "worker", "session", "run", digest("cmd").value(),
        WorkerPreparation.Receipt.OPERATORS_PREPARED);
    return new AlarmChannel.Start(worker, receipt, storage, writers, Long.MAX_VALUE, "raw-id", 1,
        List.of(new AlarmChannel.Mark("P1", "D1", 0, 1, 1000, "issuer", "proof")), bound ? binding : null);
  }

  private Decision initial() {
    var slot = new Slot(id("sustained-alarm"), id("p0"));
    var group = new BusinessKey(id("groups"), binding.groupId());
    var image = new Image(owner.head(), Map.of("input", 0L), codec, digest("state"), digest("inbox"),
        digest("delivery"), List.of(new Cell(group, digest("cell"))), List.of(), Set.of(), Set.of(), false, false);
    var plan = new Plan(id("v1"), digest("compiled"), sdk, codec, digest("contract"), Map.of("alarm", zip),
        List.of(new Slice(slot, List.of(group), 64, 1)), List.of());
    var grant = new Grant(slot, worker, owner.ownerEpoch(), owner.permitId(), image);
    var command = new Command(scope, request, 0, Operation.START, plan.version(), plan.fingerprint(), worker,
        null, null, true);
    return new Decision(operator, command, "START", new State(7, plan, null, List.of(grant), false), List.of());
  }

  private final class Memory extends AbstractPlatformTransactionManager {
    boolean active;
    Map<Long, AlarmEntry> savedRows;
    Map<String, String> savedAttempts;
    String savedLast;
    String savedLease;

    @Override protected Object doGetTransaction() { return this; }
    @Override protected boolean isExistingTransaction(Object tx) { return active; }
    @Override protected void doBegin(Object tx, TransactionDefinition definition) {
      assertFalse(active);
      active = true;
      savedRows = Map.copyOf(rows);
      savedAttempts = Map.copyOf(attempts);
      savedLease = lease;
      savedLast = last;
    }
    @Override protected void doCommit(DefaultTransactionStatus status) { active = false; }
    @Override protected void doRollback(DefaultTransactionStatus status) {
      rows.clear();
      rows.putAll(savedRows);
      attempts.clear();
      attempts.putAll(savedAttempts);
      lease = savedLease;
      last = savedLast;
      active = false;
    }
  }

  private void locked(String name) {
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    locks.add(name);
  }

  @BeforeEach void prepare() {
    decision = initial();
    when(db.lock(scope)).thenAnswer(call -> {
      locked("run");
      return write(decision.state());
    });
    when(db.decision(scope, request.value())).thenAnswer(call -> write(decision));
    when(db.latest(key)).thenAnswer(call -> {
      locked("compute");
      return attempts.get(last);
    });
    when(db.original(eq(key), anyString())).thenAnswer(call -> attempts.get(call.getArgument(1)));
    doAnswer(call -> {
      last = call.getArgument(2);
      assertNull(attempts.put(last, call.getArgument(3)));
      return null;
    }).when(db).register(eq(scope), eq(key), anyString(), anyString());
    when(db.settle(eq(key), anyString(), anyString(), anyString())).thenAnswer(call -> {
      assertEquals(last, call.getArgument(1, String.class));
      var current = io.gewu.platform.control.client.ControlJson.read(
          attempts.get(last).getBytes(java.nio.charset.StandardCharsets.UTF_8), PartitionAuthority.Attempt.class);
      if (current.outcome() != Outcome.UNKNOWN) return 0;
      attempts.put(last, call.getArgument(3));
      return 1;
    });
    when(db.lease(key)).thenAnswer(call -> {
      locked("lease");
      return lease;
    });
    doAnswer(call -> {
      lease = call.getArgument(2);
      return null;
    }).when(db).issue(eq(key), anyLong(), anyString());
    when(db.alarmHead(key)).thenAnswer(call -> {
      locked("head");
      return rows.get(0L);
    });
    when(db.alarmDetails(eq(key), anyLong(), anyInt())).thenAnswer(call -> {
      locked("details");
      return rows.tailMap(call.getArgument(1, Long.class), false).values().stream()
          .limit(call.getArgument(2, Integer.class)).toList();
    });
    when(db.insertAlarmEntries(eq(key), anyList())).thenAnswer(call -> {
      List<AlarmEntry> batch = call.getArgument(1);
      for (var row : batch) assertNull(rows.put(row.entryNo(), row));
      return batch.size();
    });
    when(db.replaceAlarmHead(eq(key), anyLong(), any())).thenAnswer(call -> {
      if (failReplace || rows.get(0L).revisionNo() != call.getArgument(1, Long.class)) return 0;
      rows.put(0L, call.getArgument(2));
      return 1;
    });
    when(db.decideAlarmEntries(eq(key), anyString(), anyList())).thenAnswer(call -> {
      List<AlarmEntry> batch = call.getArgument(2);
      for (var row : batch) {
        var previous = rows.put(row.entryNo(), row);
        assertEquals("CANDIDATE", previous.entryState());
        assertEquals(previous.entryBody(), row.entryBody());
        assertEquals(previous.frameDigest(), call.getArgument(1, String.class));
      }
      return batch.size();
    });
    session = host.attach(worker, owner.head().partition(), () -> live);
    tx.executeWithoutResult(status -> ledger.created(decision));
  }

  @AfterEach void close() throws Exception { session.close(); }

  void issue() { ledger.issue(start, approval, policy); }
  AlarmDeliveryLedger.Observation inspect() { return ledger.inspect(start, request); }

  RuntimeCommit frame(Authority writer, int count, String payload) {
    var group = new BusinessKey(id("groups"), binding.groupId());
    var results = new ArrayList<Result>();
    var routes = new ArrayList<Handoff>();
    for (int i = 0; i < count; i++) {
      var body = digest(payload + i);
      var targetRow = new Target(target.targetId(), target.bindingRevision(), id(digest("event" + i).value()), body);
      results.add(new Result(id("sustained-alarm"), id("out"), id("envelope-" + i),
          new Revision("1"), 1000, 1001L, List.of(targetRow)));
      routes.add(new Handoff(0, id("mapping"), id("p0"), group, body));
    }
    long position = writer.head().commitSeq();
    return new RuntimeCommit(2, writer.head(), writer.ownerEpoch(), writer.permitId(), position + 1,
        List.of(new Input(id("input"), position, position + 1, digest("input" + position))), writer.stateFormat(),
        digest("state"), List.of(), List.of(new Calculation(group, null, id("trigger"), results)), routes);
  }

  Lookup conclusion(RuntimeCommit frame, Outcome outcome) {
    return new Lookup(2, new RuntimeJsonCodec().reference(frame), outcome);
  }
}
