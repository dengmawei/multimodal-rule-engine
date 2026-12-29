package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.AlarmChannel.*;
import io.gewu.platform.plan.SamplingChannel.Storage;
import io.gewu.platform.plan.SamplingChannel.Writer;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.application.ManagedRunSample.digest;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 仅核对审批与命令边界，不构造已提交结果或签发实际租约。 */
class AlarmDeliveryApprovalTest {
  private final Scope scope = new Scope(id("plant"), AlarmPlan.RULE, id("operation"));
  private final IdentityProof host = new IdentityProof("worker", "session", digest("sdk").value());
  private final Receipt receipt = new Receipt("cmd", "worker", "session", "run", digest("cmd").value(),
      Receipt.OPERATORS_PREPARED);
  private final Storage storage = new Storage("plant", "run", digest("plan").value(), "cluster", "raw",
      0, 0, "journal", "log", 15000, null, 32, 16777216);
  private final List<Mark> marks = List.of(new Mark("P1", "D1", 0, 2, 1000, "issuer", "proof-1"),
      new Mark("P2", "D2", 0, 2, 1000, "issuer", "proof-2"));
  private final ExecutionPlan.HttpReceipt target = new ExecutionPlan.HttpReceipt(id("receiver"),
      new Revision("2"), digest("resource"));
  private final Delivery delivery = new Delivery("request", "graph", "3", id("U01"), target, digest("endpoint"));

  private record Legacy(IdentityProof host, Receipt receipt, Storage storage, List<Writer> writers,
                        long until, String sourceTopicId, long nextOffset, List<Mark> marks) {}

  private List<Writer> writers(int slot) {
    var writers = new ArrayList<Writer>();
    for (var stage : AlarmPlan.IDS) {
      var part = new Slot(id(stage), id("p0")).at(scope, id("version"));
      int index = writers.size();
      writers.add(new Writer(new Boundary(part, 0, 0, digest(stage)), 3, id("permit-" + stage),
          ManagedRunSample.codec, index, index == slot ? 7 : 0));
    }
    return writers;
  }

  private Start start(List<Writer> writers, Delivery binding) {
    return new Start(host, receipt, storage, writers, Long.MAX_VALUE, "raw-id", 2, marks, binding);
  }

  @Test void auditStartKeepsOldBytesAndHasNoLease() {
    var writers = writers(-1);
    var old = new Legacy(host, receipt, storage, writers, Long.MAX_VALUE, "raw-id", 2, marks);
    var bytes = WorkerPreparationCodec.write(old).getBytes(UTF_8);
    var audit = new Start(host, receipt, storage, writers, Long.MAX_VALUE, "raw-id", 2, marks);
    assertEquals(audit, WorkerPreparationCodec.read(bytes, Start.class));
    assertArrayEquals(bytes, WorkerPreparationCodec.write(audit).getBytes(UTF_8));
    assertEquals(PackageDigest.ofBytes(bytes), audit.digest());
    assertThrows(SecurityException.class, audit::deliveryWriter);
    assertThrows(SecurityException.class, () -> start(writers(2), null));
    assertThrows(SecurityException.class, () -> AlarmDispatch.requireCallback(audit,
        writers.get(2).authority(), null, 7L, audit.digest()));
  }

  @Test void onlyTheOriginalAlarmWriterAndBindingCanUseTheDeliveryEpoch() {
    var writers = writers(2);
    var start = start(writers, delivery);
    assertEquals(start, WorkerPreparationCodec.read(WorkerPreparationCodec.write(start).getBytes(UTF_8), Start.class));
    var alarm = writers.get(2).authority();
    AlarmDispatch.requireCallback(start, alarm, null, 7L, start.digest());
    for (int index : List.of(0, 1, 3, 4)) {
      assertThrows(SecurityException.class, () -> start(writers(index), delivery));
      assertThrows(SecurityException.class, () -> AlarmDispatch.requireCallback(start,
          writers.get(index).authority(), null, 7L, start.digest()));
    }
    var wrong = new ArrayList<>(writers);
    var current = writers.get(2);
    wrong.set(2, new Writer(writers.get(3).origin(), current.epoch(), current.permit(), current.format(), 2, 7));
    assertThrows(SecurityException.class, () -> start(wrong, delivery));
    assertThrows(SecurityException.class, () -> start(writers(-1), delivery));
    var stale = new Authority(alarm.head(), 2, alarm.permitId(), alarm.nextPositions(), alarm.stateFormat(), null);
    assertThrows(SecurityException.class, () -> AlarmDispatch.requireCallback(start, stale, null, 7L, start.digest()));
    assertThrows(SecurityException.class, () -> AlarmDispatch.requireCallback(start, alarm, null, 6L, start.digest()));
    var moved = start(writers, new Delivery("request", "graph", "3", id("U01"), target, digest("changed")));
    assertNotEquals(start.digest(), moved.digest());
    assertThrows(SecurityException.class, () -> AlarmDispatch.requireCallback(start, alarm, null, 7L, moved.digest()));
  }

  /** 只检查登记前候选，不构造已提交证明。 */
  private RuntimeCommit candidate(Writer writer, List<RuntimeCommit.Target> targets, PackageDigest handoff) {
    var group = new BusinessKey(id("groups"), delivery.groupId());
    var rows = new ArrayList<RuntimeCommit.Result>();
    var routes = new ArrayList<Handoff>();
    for (int i = 0; i < targets.size(); i++) {
      rows.add(new RuntimeCommit.Result(writer.origin().partition().stageId(), id("out"), id("envelope-" + i),
          new Revision("1"), 1000, 1001L, List.of(targets.get(i))));
      routes.add(new Handoff(0, id("mapping"), id("p0"), group, handoff));
    }
    return new RuntimeCommit(2, writer.origin(), writer.epoch(), writer.permit(), 1,
        List.of(new Input(id("input"), 0, 1, digest("input"))), writer.format(), digest("state"), List.of(),
        List.of(new Calculation(group, null, id("trigger"), rows)), routes);
  }

  @Test void onlyOneOriginalMappingPayloadCanOwnEachAlarmResponsibility() {
    var bound = start(writers(2), delivery);
    var writer = bound.deliveryWriter();
    var payload = digest("alarm-event");
    var event = id(digest("event").value());
    var targetRow = new RuntimeCommit.Target(target.targetId(), target.bindingRevision(), event, payload);
    var original = candidate(writer, List.of(targetRow), payload);
    AlarmDispatch.requireCallback(bound, writer.authority(), original, null, null);
    assertThrows(SecurityException.class, () -> start(writers(-1), null).requireTargets(original));
    for (var bad : List.of(
        candidate(writer, List.of(targetRow, targetRow), payload),
        candidate(writer, List.of(targetRow), digest("other")),
        candidate(bound.writers().get(4), List.of(targetRow), payload),
        candidate(writer, List.of(new RuntimeCommit.Target(id("other"), target.bindingRevision(), event, payload)), payload),
        candidate(writer, List.of(new RuntimeCommit.Target(target.targetId(), new Revision("3"), event, payload)), payload)))
      assertThrows(SecurityException.class, () -> bound.requireTargets(bad));
  }

  @Test void lostBoundResponseNeverDispatchesAgain() {
    var bound = start(writers(2), delivery);
    var audit = start(writers(-1), null);
    AlarmDispatch.requireAdvance(true, null);
    AlarmDispatch.requireAdvance(true, audit);
    assertEquals(404, assertThrows(RunStartException.class, () -> AlarmDispatch.requireAdvance(false, null)).status());
    for (var execute : List.of(false, true)) {
      var failure = assertThrows(RunStartException.class, () -> AlarmDispatch.requireAdvance(execute, bound));
      assertEquals(503, failure.status());
      assertEquals("CHANNEL_RESULT_UNKNOWN", failure.code());
    }
    assertEquals(503, assertThrows(RunStartException.class, () -> AlarmDispatch.requireAdvance(false, audit)).status());
  }

  @Test void approvalRequiresTheExactActorAndOriginalStart() {
    var grant = new AlarmDispatch.DeliveryApproval("tenant", "org", "service", "actor", delivery);
    var policy = policy("actor", Long.MAX_VALUE, Operation.START);
    grant.requireActor(scope, policy, id("request"));
    assertThrows(SecurityException.class, () -> grant.requireActor(scope, policy, id("another")));
    for (var other : List.of(policy("actor", 1, Operation.START), policy("other", Long.MAX_VALUE, Operation.START),
        policy("actor", Long.MAX_VALUE, Operation.REVOKE)))
      assertThrows(SecurityException.class, () -> grant.requireActor(scope, other, id("request")));
  }

  private ManagedRunHost.Policy policy(String actor, long until, Operation operation) {
    return new ManagedRunHost.Policy("tenant", "org", "plant", "service", actor, AlarmPlan.RULE.value(),
        "operation", until, Set.of(operation));
  }
}
