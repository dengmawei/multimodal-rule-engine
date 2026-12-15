package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InputProgress.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.TimeExecution.CommitPermit;
import io.gewu.platform.control.domain.TimeExecution.Confirmation;
import io.gewu.platform.control.domain.UnitMigration;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionFrame.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionRound.*;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.StateDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/** 固定控制面测试归属后的真实事务联验。算子部署和新 owner 分支接管另由后续任务验收。 */
class TimeExecutionExternalIT {
  private static final TimestampValue DUE = new TimestampValue(60, 0);
  private static final Revision REVISION = new Revision("1");

  @Test
  void aReplicaReceivesOnlyItsStageBindingsWhileRetainingTheOriginalFrozenPlan() throws Exception {
    var plan = plan();
    var frozen = ExecutionPlanCodec.freeze(plan);
    var stages = plan.stages();
    var operator = stages.stream().filter(stage -> stage.role() == Role.OPERATOR).findFirst().orElseThrow();
    var source = stages.stream().filter(stage -> stage.role() == Role.SOURCE).findFirst().orElseThrow();
    var bindings = plan.nodes().stream().filter(node -> operator.nodeIds().contains(node.resolved().nodeId()))
        .map(node -> new WorkerPreparation.Binding("package-protection", node.resolved().packageDigest().value(),
            node.catalogGeneration().value(), node.validationAttempt().value())).distinct().toList();
    var spec = WorkerPreparation.fingerprint("graph", "1", frozen.digest().value());
    var command = new WorkerPreparation.Command("prepare-stage", "worker-b", "session-b", "space",
        "run", "scope", "graph", "1", spec, frozen.digest().value(), frozen.payload(), bindings, null,
        operator.stageId().value());

    assertEquals(plan, command.plan());
    assertEquals(operator.nodeIds().stream().sorted().toList(),
        command.nodesForPreparation(plan).stream().map(node -> node.resolved().nodeId()).sorted().toList());
    var layout = InitialUnitPreparation.Layout.from(command);
    assertEquals(List.of(InitialUnitPreparation.Unit.singleton("scope", "run", operator.stageId().value(),
        "OPERATOR", "worker-b", "session-b")), layout.units());
    assertTrue(layout.lanes().isEmpty());
    var endpoint = new WorkerPreparation.Command("prepare-stage", "worker-b", "session-b", "space",
        "run", "scope", "graph", "1", spec, frozen.digest().value(), frozen.payload(), bindings, null,
        source.stageId().value());
    assertEquals("WORKER_STAGE_PREPARATION_PLAN_MISMATCH",
        assertThrows(IllegalArgumentException.class, endpoint::plan).getMessage());
  }

  @Test
  void aStageCommandCannotUseUnacquiredOrOtherRunsPackageReferences() throws Exception {
    var plan = plan();
    var frozen = ExecutionPlanCodec.freeze(plan);
    var command = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
    var spec = Spec.from(command, frozen);
    var row = new Row("operation", "tenant", "org", "space", "actor", "service", command.requestId(),
        command.taskId(), command.graphId(), command.graphRevision(), command.planFingerprint(),
        "run", "scope", Phase.PREPARED, spec.fingerprint(), frozen.digest().value(), frozen.payload(), null);
    var stage = plan.stages().stream().filter(item -> item.role() == Role.OPERATOR).findFirst().orElseThrow();
    var node = plan.nodes().stream().filter(item -> stage.nodeIds().contains(item.resolved().nodeId()))
        .findFirst().orElseThrow();
    var digest = node.resolved().packageDigest().value();
    var reference = new Reference("operation", "package-protection", "request", digest,
        node.resolved().operatorType(), node.catalogGeneration().value(), node.validationAttempt().value(),
        ReferenceState.ACQUIRED);
    var target = new WorkerPreparation.IdentityProof("worker-b", "session-b", digest);
    var wrongOwner = new Reference("another-operation", reference.referenceId(), reference.requestId(),
        reference.digest(), reference.operatorType(), reference.catalogGeneration(), reference.validationAttemptId(),
        ReferenceState.ACQUIRED);
    var pending = new Reference("operation", reference.referenceId(), reference.requestId(), reference.digest(),
        reference.operatorType(), reference.catalogGeneration(), reference.validationAttemptId(), ReferenceState.PENDING);

    var wire = row.stageWorkerCommand("prepare-stage", target, stage.stageId(), List.of(reference));
    assertEquals(stage.stageId().value(), wire.selectedStageId());
    assertEquals(spec.fingerprint(), wire.runSpecFingerprint());
    assertEquals("STAGE_PACKAGE_PROTECTION_REQUIRED", assertThrows(RunStartException.class,
        () -> row.stageWorkerCommand("prepare-stage", target, stage.stageId(), List.of(wrongOwner))).code());
    assertEquals("STAGE_PACKAGE_PROTECTION_REQUIRED", assertThrows(RunStartException.class,
        () -> row.stageWorkerCommand("prepare-stage", target, stage.stageId(), List.of(pending))).code());
  }

  @Test @Timeout(90)
  void stageReplicaPreparationKeepsAssignmentsAndReplaysTheOriginalOperation() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = ControlPersistence.dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(database);
      TimeInputExternalIT.applyMigration(database, "V037__task_stage_replica.sql");
      TimeInputExternalIT.applyMigration(database, "V038__task_unit_migration.sql");
      var runtime = runtime(database);
      var store = runtime.store(false);
      var plan = plan();
      var actor = TimeInputExternalIT.actor("stage-replica-it-" + UUID.randomUUID());
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      store.references(actor, row).forEach(reference -> store.recordAcquired(actor, row, reference));
      var stage = plan.stages().stream().filter(item -> item.role() == Role.OPERATOR).findFirst().orElseThrow();
      var existing = binding(row, stage.stageId(), "device-d42");
      String baselineCommand = UUID.randomUUID().toString();
      runtime.openFixtureWithCommand(actor, row, baselineCommand, existing);
      var worker = new WorkerPreparation.IdentityProof("worker-b", "session-b", row.planPayloadDigest());
      runtime.transactions().executeWithoutResult(ignored -> {
        var baselineWire = row.workerCommand(baselineCommand, "worker", "session", store.references(actor, row));
        assertEquals(1, runtime.runMapper().insertWorker(new WorkerCommand(row.operationId(), baselineCommand, "worker",
            "session", worker.sdkDigest(), baselineWire.digest(), WorkerPreparation.Receipt.OPERATORS_PREPARED, null, null)));
      });
      var original = store.readInitialAuthority(actor, row);

      var prepared = store.reserveStageReplica(actor, row, "placement", stage.stageId(), worker);
      assertEquals("PREPARING", prepared.state().name());
      assertEquals(prepared, runtime.store(false).readStageReplica(actor, row, "placement"));
      assertEquals(prepared, store.reserveStageReplica(actor, row, "placement", stage.stageId(), worker));
      assertEquals("STAGE_REPLICA_REQUEST_CONFLICT", assertThrows(RunStartException.class,
          () -> store.reserveStageReplica(actor, row, "placement", stage.stageId(),
              new WorkerPreparation.IdentityProof("worker-c", "session-c", worker.sdkDigest()))).code());

      var wire = row.stageWorkerCommand(prepared.commandId(), worker, stage.stageId(), store.references(actor, row));
      var layout = InitialUnitPreparation.Layout.from(wire);
      var wrong = new InitialUnitPreparation.Ready(wire.commandId(), "other-session", wire.digest(), layout.digest());
      assertEquals("STAGE_REPLICA_PREPARATION_PROOF_MISMATCH", assertThrows(RunStartException.class,
          () -> store.recordStageReplicaReady(actor, row, "placement", wrong)).code());
      var proof = new InitialUnitPreparation.Ready(wire.commandId(), wire.sessionId(), wire.digest(), layout.digest());
      var ready = store.recordStageReplicaReady(actor, row, "placement", proof);
      assertEquals("READY", ready.state().name());
      assertEquals(ready, store.recordStageReplicaReady(actor, row, "placement", proof));
      assertEquals(original, store.readInitialAuthority(actor, row));

      var active = new Assignment(row.operationId(), stage.stageId().value(), "unit-on-replica", ready.replicaId(),
          worker.workerId(), worker.sessionId(), "replica-permit-" + UUID.randomUUID(), 1, 1,
          "replica-branch-" + UUID.randomUUID(), Assignment.ARMED);
      assertEquals(1, runtime.runMapper().insertAssignment(active));
      assertEquals("STAGE_REPLICA_UNITS_STILL_ASSIGNED", assertThrows(RunStartException.class,
          () -> store.beginStageReplicaDrain(actor, row, "placement")).code());
      assertEquals(ready, store.readStageReplica(actor, row, "placement"));

      // 只在本夹具模拟上层已移出的归属。这个用例验证排空门，不作为 Unit 迁移证据。
      assertEquals(2, runtime.runMapper().revokeAssignments(row));
      var draining = store.beginStageReplicaDrain(actor, row, "placement");
      assertEquals("DRAINING", draining.state().name());
      var oldClose = new WorkerPreparation.Receipt(wire.commandId(), worker.workerId(), "stale-session", row.runId(),
          wire.digest(), WorkerPreparation.Receipt.CLOSED);
      assertEquals("STAGE_REPLICA_CLOSE_PROOF_MISMATCH", assertThrows(RunStartException.class,
          () -> store.recordStageReplicaClosed(actor, row, "placement", oldClose)).code());
      assertEquals(draining, store.readStageReplica(actor, row, "placement"));
      var close = new WorkerPreparation.Receipt(wire.commandId(), worker.workerId(), worker.sessionId(), row.runId(),
          wire.digest(), WorkerPreparation.Receipt.CLOSED);
      var closed = store.recordStageReplicaClosed(actor, row, "placement", close);
      assertEquals("CLOSED", closed.state().name());
      assertEquals(closed, store.recordStageReplicaClosed(actor, row, "placement", close));
    }
  }

  @Test @Timeout(150)
  void aUnitCutFencesOldWorkWhileAnotherLaneKeepsSettling() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = ControlPersistence.dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(database);
      TimeInputExternalIT.applyMigration(database, "V037__task_stage_replica.sql");
      TimeInputExternalIT.applyMigration(database, "V038__task_unit_migration.sql");
      TimeInputExternalIT.applyMigration(database, "V039__task_time_position_completion.sql");
      var runtime = runtime(database);
      var store = runtime.store(false, SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, true);
      var plan = plan();
      var actor = TimeInputExternalIT.actor("unit-migration-it-" + UUID.randomUUID());
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      store.references(actor, row).forEach(reference -> store.recordAcquired(actor, row, reference));
      var stage = plan.stages().stream().filter(item -> item.role() == Role.OPERATOR).findFirst().orElseThrow();
      var registration = store.registerTimeInput(actor, row,
          new RegistrationRequest(REVISION, List.of(new Partition("p0", 1), new Partition("p1", 1))));
      var firstLane = registration.lanes().get(0).dependency();
      var secondLane = registration.lanes().get(1).dependency();
      String baselineCommand = UUID.randomUUID().toString();
      runtime.openFixtureWithCommand(actor, row, baselineCommand);
      var worker = new WorkerPreparation.IdentityProof("worker-b", "session-b", row.planPayloadDigest());
      var baselineWire = row.workerCommand(baselineCommand, "worker", "session", store.references(actor, row));
      assertEquals(1, runtime.runMapper().insertWorker(new WorkerCommand(row.operationId(), baselineCommand, "worker",
          "session", worker.sdkDigest(), baselineWire.digest(), WorkerPreparation.Receipt.OPERATORS_PREPARED, null, null)));

      var first = keyedRequest(firstLane, 1, "D42");
      store.admitTimeInput(actor, row, first);
      var initial = store.issueTimeFrame(actor, row);
      var initialRoute = store.readTimeDispatchRoute(actor, row, initial.work().round().binding());
      assertEquals(baselineCommand, initialRoute.initialCommand().commandId());
      assertEquals(initialRoute.gate().sessionId(), initialRoute.owner().sessionId());
      var initialFrame = acceptIssue(store, actor, row, initial);
      var binder = initialFrame.round().binding();
      var replica = store.reserveStageReplica(actor, row, "placement", stage.stageId(), worker);
      store.recordStageReplicaReady(actor, row, "placement", new InitialUnitPreparation.Ready(replica.commandId(),
          replica.sessionId(), replica.commandDigest(), replica.layoutDigest()));
      var request = new UnitMigration.Request(stage.stageId().value(), binder.unitId().value(), replica.placementId(), 1);
      var migration = store.beginUnitMigration(actor, row, "movement", request);
      assertEquals(migration, store.beginUnitMigration(actor, row, "movement", request));
      assertEquals("STAGE_REPLICA_MIGRATION_PENDING", assertThrows(RunStartException.class,
          () -> store.beginStageReplicaDrain(actor, row, "placement")).code());
      var copy = store.nextUnitMigrationCopy(actor, row, "movement").copy();
      assertEquals(initialFrame.reference(), copy.through());
      // 复制应答未知时，原 owner 可继续执行；重启后的控制面仍须先重放原复制批次。
      var second = keyedRequest(firstLane, 2, "D42");
      store.admitTimeInput(actor, row, second);
      var secondFrame = acceptIssue(store, actor, row, store.issueTimeFrame(actor, row));
      assertEquals(copy, runtime.store(false).nextUnitMigrationCopy(actor, row, "movement").copy());
      var simulatedCopyReceipt = new TimeUnitPreparation.Ready(replica.commandId(), replica.sessionId(), copy.migrationId(),
          copy.through(), copy.digest());
      store.recordUnitMigrationCopy(actor, row, "movement", copy, simulatedCopyReceipt);

      var nextForMoving = keyedRequest(firstLane, 3, "D42");
      store.admitTimeInput(actor, row, nextForMoving);
      var staleWork = store.issueTimeFrame(actor, row);
      var frozen = store.freezeUnitMigration(actor, row, "movement");
      assertEquals(UnitMigration.State.FROZEN, frozen.state());
      assertEquals(frozen, runtime.store(false).readUnitMigration(actor, row, "movement"));
      assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
          () -> store.readTimeDispatchRoute(actor, row, staleWork.work().round().binding())).code());
      assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
          () -> acceptIssue(store, actor, row, staleWork)).code());

      var otherDevice = keyedRequest(secondLane, 1, "D43");
      store.admitTimeInput(actor, row, otherDevice);
      var otherWork = store.issueTimeFrame(actor, row);
      assertEquals(otherDevice.input(), otherWork.work().round().input());
      var otherFrame = acceptIssue(store, actor, row, otherWork);
      var otherBeforeSwitch = store.readInitialAuthority(actor, row).requireArmedUnit(row, otherFrame.round().binding());
      var sharedLane = keyedRequest(firstLane, 4, "D43");
      store.admitTimeInput(actor, row, sharedLane);
      var bypassed = store.issueTimeFrame(actor, row);
      assertNotNull(bypassed.work(), "同一 Lane 中未迁移键应可越过冻结中的 D42");
      assertEquals(sharedLane.input(), bypassed.work().round().input());
      acceptIssue(store, actor, row, bypassed);
      assertNull(store.issueTimeFrame(actor, row).work(), "间隙完成事实存在时不能重算越过切点的输入");
      var execution = new MyBatisTimeExecution(runtime.sessions().getMapper(TimeExecutionMapper.class),
          new MyBatisTimeInput(runtime.sessions().getMapper(TimeInputMapper.class)), null, true);
      var snapshotWithGap = store.readInitialAuthority(actor, row);
      var materials = execution.recoveryMaterial(row, execution.recoveryHeads(row, snapshotWithGap.assignments()));
      assertEquals(execution.recoveryDigest(row, null), execution.recoveryDigest(row, materials.processed()));

      assertEquals("UNIT_MIGRATION_FINAL_PROOF_MISMATCH", assertThrows(RunStartException.class,
          () -> store.switchUnitMigration(actor, row, "movement")).code());
      var delta = store.nextUnitMigrationCopy(actor, row, "movement").copy();
      assertEquals(initialFrame.reference(), delta.after());
      assertEquals(secondFrame.reference(), delta.through());
      var finalCopyReceipt = new TimeUnitPreparation.Ready(replica.commandId(), replica.sessionId(), delta.migrationId(),
          delta.through(), delta.digest());
      store.recordUnitMigrationCopy(actor, row, "movement", delta, finalCopyReceipt);
      var sql = new org.springframework.jdbc.core.JdbcTemplate(database);
      String changeFrame = "UPDATE task_time_execution_frame SET payload=?"
          + " WHERE operation_id=? AND stage_id=? AND unit_id=? AND state_seq=?";
      String originalFrame = ExecutionTimeCodec.writeFrame(secondFrame);
      assertEquals(1, sql.update(changeFrame, "{}", row.operationId(), stage.stageId().value(), binder.unitId().value(), 2));
      try {
        assertEquals("TIME_EXECUTION_FRAME_EVIDENCE_MISMATCH", assertThrows(RunStartException.class,
            () -> store.switchUnitMigration(actor, row, "movement")).code());
        assertEquals(UnitMigration.State.FROZEN, store.readUnitMigration(actor, row, "movement").state());
      } finally {
        assertEquals(1, sql.update(changeFrame, originalFrame, row.operationId(), stage.stageId().value(), binder.unitId().value(), 2));
      }
      var storeWithFailedAudit = runtime.storeWithAuditFailure("UNIT_MIGRATION_OWNERSHIP_SWITCHED",
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, true);
      assertEquals("START_ATOMIC_WRITE_FAILED", assertThrows(IllegalStateException.class,
          () -> storeWithFailedAudit.switchUnitMigration(actor, row, "movement")).getMessage());
      assertEquals(UnitMigration.State.FROZEN, store.readUnitMigration(actor, row, "movement").state());
      assertEquals(binder.commitBranchId().value(), store.readInitialAuthority(actor, row).assignments().stream()
          .filter(owner -> binder.unitId().value().equals(owner.unitId())).findFirst().orElseThrow().commitBranchId());
      var switched = store.switchUnitMigration(actor, row, "movement");
      assertEquals(UnitMigration.State.SWITCHED, switched.state());
      assertEquals(switched, store.switchUnitMigration(actor, row, "movement"));
      var snapshot = store.readInitialAuthority(actor, row);
      assertEquals(otherBeforeSwitch, snapshot.requireArmedUnit(row, otherFrame.round().binding()));
      var continuation = store.issueTimeFrame(actor, row);
      assertEquals(nextForMoving.input(), continuation.work().round().input());
      assertEquals(secondFrame.reference(), continuation.work().primedPrefix().through());
      assertEquals(finalCopyReceipt.copyDigest(), continuation.work().primedPrefix().copyDigest());
      assertEquals(2, continuation.work().round().binding().ownerEpoch());
      assertEquals(replica.sessionId(), snapshot.requireArmedUnit(row, continuation.work().round().binding()).sessionId());
      var movedRoute = store.readTimeDispatchRoute(actor, row, continuation.work().round().binding());
      assertEquals(replica.sessionId(), movedRoute.owner().sessionId());
      assertNull(movedRoute.initialCommand());
      assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
          () -> store.readTimeDispatchRoute(actor, row, staleWork.work().round().binding())).code());
      var continued = acceptIssue(store, actor, row, continuation);
      assertEquals(3, continued.stateSeq());
      assertEquals(secondFrame.reference(), continued.round().predecessor());
      var reconciliation = store.issueTimeFrame(actor, row);
      assertTrue(reconciliation.sourceSettled(), "缺口已合上，按已完成证据推进 Lane，无须重新执行 D43");
      assertNull(reconciliation.work());

      // 目标尚未取得新执行权时撤销，只恢复原归属，并废弃冻结前已经签出的提交许可。
      var cancelRequest = new UnitMigration.Request(stage.stageId().value(), otherBeforeSwitch.unitId(),
          replica.placementId(), otherBeforeSwitch.ownerEpoch());
      store.beginUnitMigration(actor, row, "cancelled-movement", cancelRequest);
      var cancelCopy = store.nextUnitMigrationCopy(actor, row, "cancelled-movement").copy();
      var cancelCopyReceipt = new TimeUnitPreparation.Ready(replica.commandId(), replica.sessionId(),
          cancelCopy.migrationId(), cancelCopy.through(), cancelCopy.digest());
      store.recordUnitMigrationCopy(actor, row, "cancelled-movement", cancelCopy, cancelCopyReceipt);

      var afterCancel = keyedRequest(secondLane, 2, "D43");
      store.admitTimeInput(actor, row, afterCancel);
      var beforeCancel = store.issueTimeFrame(actor, row);
      assertEquals(UnitMigration.State.FROZEN, store.freezeUnitMigration(actor, row, "cancelled-movement").state());
      assertNull(store.issueTimeFrame(actor, row).work());

      var cancelled = runtime.store(false).cancelUnitMigration(actor, row, "cancelled-movement");
      assertEquals(UnitMigration.State.CANCELLED, cancelled.state());
      assertEquals(cancelled, store.cancelUnitMigration(actor, row, "cancelled-movement"));
      assertEquals(cancelled, store.switchUnitMigration(actor, row, "cancelled-movement"));
      assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
          () -> acceptIssue(store, actor, row, beforeCancel)).code());
      var resumed = store.issueTimeFrame(actor, row);
      assertEquals(afterCancel.input(), resumed.work().round().input());
      var resumedOwner = store.readInitialAuthority(actor, row).requireArmedUnit(row, resumed.work().round().binding());
      assertEquals(otherBeforeSwitch.sessionId(), resumedOwner.sessionId());
      assertEquals(otherBeforeSwitch.ownerEpoch(), resumedOwner.ownerEpoch());
      assertTrue(resumedOwner.assignmentRevision() > otherBeforeSwitch.assignmentRevision());
      assertEquals(3, acceptIssue(store, actor, row, resumed).stateSeq());
    }
  }

  private static Request keyedRequest(Dependency lane, long position, String device) {
    var known = TimeInputExternalIT.data(lane, position, device + "-" + position).input();
    var codec = new AppendEventJsonCodec();
    var record = codec.decode(known.eventPayload());
    var value = record.value();
    var relabeled = new EventRecord(record.eventId(), new OutputRecord(value.recordKind(), new PublicValue.TextValue(device),
        value.eventTime(), value.payload(), value.quality(), value.change()), record.trace());
    return new Request(REVISION, new Input(Kind.DATA, known.position(), id(device + "-" + position + "-delivery"),
        null, codec.encode(relabeled)));
  }

  private static ExecutionFrame acceptIssue(MyBatisRunStartStore store, Actor actor, Row row,
      io.gewu.platform.control.domain.TimeExecution.Issued issued) {
    var work = issued.work();
    var frame = frame(work.round(), work.round().unitSequence(), null, work.inputProgress(), List.of());
    store.commitTimeFrame(actor, row, work, frame, issued.permit());
    store.confirmTimeFrame(actor, row, work.round().binding(), frame.reference());
    return frame;
  }

  @Test @Timeout(150)
  void timerFrameIsAtomicAndRecoveredAndStageWatermarkWaitsForBothUnitConfirmations(@TempDir Path temporary)
      throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var source = ControlPersistence.dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(source);
      TimeInputExternalIT.applyMigration(source, "V018__task_time_execution.sql");
      var runtime = runtime(source);
      var store = runtime.store(false);
      var plan = plan();
      var actor = TimeInputExternalIT.actor("time-frame-it-" + UUID.randomUUID());
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var registration = store.registerTimeInput(actor, row,
          new RegistrationRequest(REVISION, List.of(new Partition("p0", 1), new Partition("p1", 1))));
      var lane = registration.lanes().get(0).dependency();
      var secondLane = registration.lanes().get(1).dependency();
      var data = TimeInputExternalIT.data(lane, 1, "sample").input();
      var inputW = InputProgressTest.input(lane, 2, Kind.WATERMARK, 60).input();
      var otherW = InputProgressTest.input(secondLane, 1, Kind.WATERMARK, 80).input();
      var otherIdle = InputProgressTest.input(secondLane, 2, Kind.INPUT_IDLE, 0).input();
      store.admitTimeInput(actor, row, new Request(REVISION, data));
      store.admitTimeInput(actor, row, new Request(REVISION, inputW));
      store.admitTimeInput(actor, row, new Request(REVISION, otherW));
      store.admitTimeInput(actor, row, new Request(REVISION, otherIdle));
      var stage = plan.stages().stream().filter(value -> value.role() == Role.OPERATOR).findFirst().orElseThrow();
      var node = stage.nodeIds().get(0);
      var a = binding(row, stage.stageId(), "a");
      var b = binding(row, stage.stageId(), "b");
      runtime.openFixture(actor, row, a, b);

      var timer = new Timer(node, id("window-60"), 1, 1, DUE, null);
      var key = new StateKey(node, id("count"), "\"window\"");
      var first = ExecutionFrame.of(ExecutionRound.input(a, 1, null, DUE, data), 1,
          List.of(new StateChange(key, SampleState.CODEC_ID, REVISION, "\"1\"")),
          List.of(new TimerChange(TimerAction.REGISTER, timer)), List.of(lane(lane, 1)), null, List.of());
      commit(store, actor, row, first);
      var prefix = new MyBatisTimeExecution(runtime.sessions().getMapper(TimeExecutionMapper.class),
          new MyBatisTimeInput(runtime.sessions().getMapper(TimeInputMapper.class)));
      var ownership = store.readInitialAuthority(actor,row);
      assertEquals("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED",assertThrows(RunStartException.class,
          () -> prefix.requireDebugPrefixSettled(row,ownership)).code());
      store.confirmTimeFrame(actor, row, a, first.reference());
      // 未来定时器保存在原帧；在 W 尚未到达时，封口不能执行它。
      prefix.requireDebugPrefixSettled(row,ownership);
      assertTrue(prefix.pendingKafkaCaptures(row, () -> ownership).isEmpty());

      var progressB = frame(ExecutionRound.input(b, 1, null, DUE, otherW), 1, null, List.of(lane(secondLane, 1)), List.of());
      commit(store, actor, row, progressB);
      var pending = new Progress(null, DUE, WatermarkStep.CALLBACK_PENDING, null, null, false);
      var armedA = frame(ExecutionRound.input(a, 2, first.reference(), DUE, inputW), 2, pending, List.of(), List.of());
      commit(store, actor, row, armedA);
      var aheadOfBarrier = frame(ExecutionRound.input(b, 2, progressB.reference(), DUE, otherIdle), 2, null,
          List.of(lane(secondLane, 2)), List.of());
      assertEquals("TIME_EXECUTION_STAGE_WATERMARK_PENDING", assertThrows(RunStartException.class, () ->
          commit(store, actor, row, aheadOfBarrier)).code());
      var pendingTimers = new Progress(null, DUE, WatermarkStep.TIMERS_PENDING, null, null, false);
      var callbackA = frame(control(a, armedA, Kind.WATERMARK_CALLBACK, inputW), 3, pendingTimers, List.of(), List.of());
      commit(store, actor, row, callbackA);

      var firing = ExecutionRound.timer(a, 4, callbackA.reference(), DUE, timer);
      var originalRecord = new AppendEventJsonCodec().decode(data.eventPayload());
      String result = new AppendEventJsonCodec().encode(new EventRecord(id("effect-timer"),
          originalRecord.value(), java.util.Map.of()));
      var timerFrame = ExecutionFrame.of(firing, 4, List.of(new StateChange(key, SampleState.CODEC_ID, REVISION, null)),
          List.of(new TimerChange(TimerAction.CONSUME, timer)), List.of(), pendingTimers,
          List.of(new Emission(id("effect-timer"), id("out"), OutputKind.DATA, null, result)));
      var firingWork = work(store, actor, row, timerFrame);

      assertThrows(IllegalStateException.class, () -> commit(runtime.store(true), actor, row, timerFrame));
      assertEquals("TIME_EXECUTION_FRAME_NOT_FOUND", assertThrows(RunStartException.class, () ->
          store.readTimeFrame(actor, row, a, firing.triggerId().value())).code());
      var afterRollback = store.recoverTimeUnit(actor, row, a);
      assertEquals(List.of(first, armedA, callbackA), afterRollback.frames());
      assertEquals(first.reference(), afterRollback.confirmed());
      assertFalse(commit(store, actor, row, timerFrame).recoveryConfirmed());
      assertEquals(timerFrame.reference(), store.readTimeFrame(actor, row, a, firing.triggerId().value()).frame());
      assertEquals("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED", assertThrows(RunStartException.class, () ->
          store.confirmedTimeOutputs(actor, row, a, timerFrame.reference())).code());
      assertTrue(prefix.pendingKafkaCaptures(row, () -> ownership).isEmpty());

      String recovered = recoverInNewProcess(config, actor, row, a, temporary);
      assertEquals("TIME_EXECUTION_RECOVERED frames=4 confirmed=1 head=" + timerFrame.reference().digest().value(), recovered);
      assertEquals(timerFrame.reference(), commit(store, actor, row, timerFrame).frame());
      store.confirmTimeFrame(actor, row, a, timerFrame.reference());
      assertEquals(timerFrame.outputs(), store.confirmedTimeOutputs(actor, row, a, timerFrame.reference()));
      assertEquals(List.of(new Confirmation(a, timerFrame.reference())),
          prefix.pendingKafkaCaptures(row, () -> ownership));

      var published = new Progress(DUE, null, WatermarkStep.NONE, null, null, false);
      var heads = mock(TimeExecutionMapper.class, delegatesTo(runtime.sessions().getMapper(TimeExecutionMapper.class)));
      var publisher = new MyBatisRunStartStore(runtime.runMapper(), runtime.transactions(), Clock.systemUTC(), null,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          runtime.sessions().getMapper(TimeInputMapper.class), heads);
      var publishA = frame(control(a, timerFrame, Kind.PUBLISH_WATERMARK, inputW), 5, published, List.of(),
          List.of(watermark("a")));
      var publishAWork = work(store, actor, row, publishA);
      publisher.commitTimeFrame(actor, row, publishAWork, publishA,
          new CommitPermit(publishAWork.digest(), Long.MAX_VALUE));
      verify(heads, never()).stageHeads(row.operationId(), stage.stageId().value());
      verify(heads).head(row.operationId(), stage.stageId().value(), b.unitId().value());
      store.confirmTimeFrame(actor, row, a, publishA.reference());
      assertEquals("DURABLE_ACCEPTED", store.readTimeInputReceipt(actor, row, inputW.deliveryId().value()).state());
      assertWithheld(store, actor, row, a, publishA.reference());

      // A 已发布而 B 尚未启动原推进，只有处理同一原因才能继续。
      assertEquals("TIME_EXECUTION_STAGE_WATERMARK_PENDING", assertThrows(RunStartException.class, () ->
          commit(store, actor, row, aheadOfBarrier)).code());
      var armedB = frame(ExecutionRound.input(b, 2, progressB.reference(), DUE, inputW), 2, pending, List.of(), List.of());
      var callbackB = frame(control(b, armedB, Kind.WATERMARK_CALLBACK, inputW), 3, pendingTimers, List.of(), List.of());
      commit(store, actor, row, armedB);
      commit(store, actor, row, callbackB);
      var publishB = frame(control(b, callbackB, Kind.PUBLISH_WATERMARK, inputW), 4, published, List.of(lane(lane, 2)),
          List.of(watermark("b")));
      var publishBWork = work(store, actor, row, publishB);
      clearInvocations(heads);
      publisher.commitTimeFrame(actor, row, publishBWork, publishB,
          new CommitPermit(publishBWork.digest(), Long.MAX_VALUE));
      verify(heads).stageHeads(row.operationId(), stage.stageId().value());
      assertEquals("SETTLED", store.readTimeInputReceipt(actor, row, inputW.deliveryId().value()).state());
      assertEquals(60_000L, store.readTimeInput(actor, row).binding().safeWatermarkMillis());
      assertWithheld(store, actor, row, a, publishA.reference());
      store.confirmTimeFrame(actor, row, b, publishB.reference());
      assertEquals("TIME_EXECUTION_CAPTURE_PENDING",assertThrows(RunStartException.class,
          () -> prefix.requireDebugPrefixSettled(row,ownership)).code());
      store.captureTimeFrame(actor, row, new Confirmation(a, timerFrame.reference()));
      prefix.requireDebugPrefixSettled(row,ownership);
      assertTrue(prefix.pendingKafkaCaptures(row, () -> ownership).isEmpty());
      assertEquals("TIME_EXECUTION_RELEASE_PROOF_REQUIRED",assertThrows(RunStartException.class,
          () -> prefix.requireNoActiveResponsibility(row)).code());
      assertEquals(publishA.outputs(), store.confirmedTimeOutputs(actor, row, a, publishA.reference()));
      String confirmedRecovery = recoverInNewProcess(config, actor, row, a, temporary);
      assertEquals("TIME_EXECUTION_RECOVERED frames=5 confirmed=5 head=" + publishA.reference().digest().value(),
          confirmedRecovery);

      runtime.transactions().executeWithoutResult(status -> {
        var current = runtime.runMapper().lock(actor, row.requestId());
        assertEquals(2, runtime.runMapper().revokeAssignments(current));
      });
      assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class, () ->
          store.commitTimeFrame(actor, row, firingWork, timerFrame, new CommitPermit(firingWork.digest(), Long.MAX_VALUE))).code());
      System.out.println(recovered);
      System.out.println(confirmedRecovery);
      System.out.printf("TIME_EXECUTION_BARRIER_CONFIRMED operation=%s frames=5+4%n", row.operationId());
    }
  }

  private static io.gewu.platform.control.domain.TimeExecution.Receipt commit(
      MyBatisRunStartStore store, Actor actor, Row run, ExecutionFrame candidate) {
    var work = work(store, actor, run, candidate);
    return store.commitTimeFrame(actor, run, work, candidate, new CommitPermit(work.digest(), Long.MAX_VALUE));
  }

  private static TimeExecutionWork work(MyBatisRunStartStore store, Actor actor, Row run, ExecutionFrame candidate) {
    var round = candidate.round();
    var predecessor = round.predecessor();
    var prior = predecessor == null ? List.<ExecutionFrame>of()
        : store.recoverTimeUnit(actor, run, round.binding()).frames().subList(0, (int) predecessor.stateSeq());
    return new TimeExecutionWork(round, "\"fixture\"", prior, null, candidate.inputProgress());
  }

  private static void assertWithheld(MyBatisRunStartStore store, Actor actor, Row row, Binding binding, FrameRef frame) {
    assertEquals("TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING", assertThrows(RunStartException.class, () ->
        store.confirmedTimeOutputs(actor, row, binding, frame)).code());
  }

  private static ExecutionFrame frame(ExecutionRound round, long sequence, Progress progress, List<LaneProgress> lanes,
      List<Emission> outputs) {
    return ExecutionFrame.of(round, sequence, List.of(), List.of(), lanes, progress, outputs);
  }

  private static ExecutionRound control(Binding binding, ExecutionFrame prior, Kind kind, Input source) {
    return ExecutionRound.control(binding, prior.round().unitSequence() + 1, prior.reference(), DUE,
        new Control(kind, source.deliveryId(), DUE, null));
  }

  private static Emission watermark(String unit) {
    return new Emission(id("watermark-" + unit), id("out"), OutputKind.WATERMARK, DUE, null);
  }

  private static LaneProgress lane(Dependency lane, long settled) {
    return new LaneProgress(id(lane.laneId()), REVISION, 2, settled);
  }

  private static Identity id(String s) { return new Identity(s); }

  private static Binding binding(Row row, Identity stage, String label) {
    return new Binding(id(row.runId()), id(row.runScope()), stage, id("unit-" + label), id("branch-" + UUID.randomUUID()),
        1, id("permit-" + UUID.randomUUID()), new PackageDigest(row.runSpecFingerprint()),
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
  }

  static RuntimeFixture runtime(DataSource source) throws Exception {
    var sessions = new SqlSessionTemplate(ControlPersistence.sessions(source));
    return new RuntimeFixture(sessions, new TransactionTemplate(new DataSourceTransactionManager(source)),
        sessions.getMapper(RunStartMapper.class));
  }

  record RuntimeFixture(SqlSessionTemplate sessions, TransactionTemplate transactions, RunStartMapper runMapper) {
    MyBatisRunStartStore store(boolean failAudit) {
      return store(failAudit, SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS);
    }

    MyBatisRunStartStore store(boolean failAudit, long permitMillis) {
      return store(failAudit, permitMillis, false);
    }

    MyBatisRunStartStore store(boolean failAudit, long permitMillis, boolean independentPositions) {
      return storeWithAuditFailure(failAudit ? "TIME_FRAME_COMMITTED" : null, permitMillis, independentPositions);
    }

    MyBatisRunStartStore storeWithAuditFailure(String failingAudit, long permitMillis, boolean independentPositions) {
      var selected = failingAudit != null ? (RunStartMapper) Proxy.newProxyInstance(RunStartMapper.class.getClassLoader(),
          new Class<?>[]{RunStartMapper.class}, (proxy, method, args) -> {
            if (method.getName().equals("audit") && failingAudit.equals(args[2])) return 0;
            try { return method.invoke(runMapper, args); }
            catch (InvocationTargetException wrapped) { throw wrapped.getCause(); }
          }) : runMapper;
      return new MyBatisRunStartStore(selected, transactions, Clock.systemUTC(), null,
          permitMillis, SampleExecution.MAX_CAPTURE_EFFECTS,
          sessions.getMapper(TimeInputMapper.class), sessions.getMapper(TimeExecutionMapper.class), null, null,
          io.gewu.platform.control.domain.StageExchange.MAX_RETAINED_RECORDS, null, null, null,
          sessions.getMapper(TimeExecutionMapper.class), null, null, independentPositions);
    }

    void openFixture(Actor actor, Row row, Binding... bindings) {
      openFixtureWithCommand(actor, row, "command", bindings);
    }

    private void openFixtureWithCommand(Actor actor, Row row, String commandId, Binding... bindings) {
      transactions.executeWithoutResult(status -> {
        var current = runMapper.lock(actor, row.requestId());
        var gate = new Gate(row.operationId(), row.runId(), row.runScope(), "decision-" + UUID.randomUUID(),
            commandId, "worker", "session", row.planPayloadDigest(), Gate.RUNNING, 1);
        assertEquals(1, runMapper.insertGate(gate));
        for (var binding : bindings) {
          assertEquals(1, runMapper.insertAssignment(new Assignment(row.operationId(), binding.stageId().value(),
              binding.unitId().value(), "replica", gate.workerId(), gate.sessionId(), binding.permitId().value(),
              binding.ownerEpoch(), 1, binding.commitBranchId().value(), Assignment.ARMED)));
        }
        assertEquals(1, runMapper.phase(current, Phase.PREPARED, null));
      });
    }
  }

  static ExecutionPlan plan() throws Exception {
    return plan(false);
  }

  static ExecutionPlan plan(boolean bounded) throws Exception {
    var payload = Files.readString(Path.of(System.getProperty("time.input.plan")));
    var source = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)), payload));
    var contract = source.exchanges().get(0).edge().contract();
    var keyed = new NodeRequirements.Partition(id("devices"), contract.keySemantics());
    var nodes = source.nodes().stream().map(spec -> {
      var before = spec.resolved();
      var old = before.requirements();
      boolean finalizes = bounded && spec.role() == Role.OPERATOR;
      var time = finalizes ? new NodeRequirements.Time(old.time().domain(), old.time().profile(), false, true) : old.time();
      var demand = new NodeRequirements(spec.role() == Role.OPERATOR ? keyed : old.partition(), time,
          spec.role() == Role.SINK ? id("unordered") : old.orderingProfile(), old.asyncMode(), old.outputChanges(),
          old.publicationProfile(), old.resourceClass());
      var states = spec.role() != Role.OPERATOR ? List.<StateDescriptor>of()
          : List.of(new StateDescriptor(before.nodeId(), "count", StateDescriptor.Kind.VALUE, contract.keySemantics(),
              ValueType.Primitive.INT64, null, ValueType.Primitive.STRING, SampleState.CODEC_ID, REVISION,
              StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(128, 1)));
      var resolved = new ResolvedNode(before.nodeId(), before.operatorType(), before.packageDigest(), before.canonicalConfig(),
          before.configFingerprint(), before.portShape(), before.outputContracts(), states, demand, before.fixedDependencies(),
          finalizes ? Set.of("EVENT_TIME_TIMER_V1", "NAMESPACED_VALUE_STATE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL")
              : Set.of("EVENT_TIME_TIMER_V1", "NAMESPACED_VALUE_STATE_V1"), before.diagnostics());
      return new NodeSpec(resolved, spec.catalogGeneration(), spec.validationAttempt(), spec.role(), spec.connector(),
          spec.resourceContextFingerprint());
    }).toList();
    var stages = source.stages().stream().map(stage -> new StageSpec(stage.stageId(), stage.nodeIds(), stage.role(),
        nodes.stream().filter(spec -> stage.nodeIds().contains(spec.resolved().nodeId())).findFirst().orElseThrow()
            .resolved().requirements(), stage.inputPorts(), stage.outputPorts(), stage.internalEdges())).toList();
    var operator = stages.stream().filter(value -> value.role() == Role.OPERATOR).findFirst().orElseThrow();
    var exchanges = source.exchanges().stream().map(edge -> {
      var target = stages.stream().filter(stage -> stage.stageId().equals(edge.toStage())).findFirst().orElseThrow();
      return new ExchangeSpec(edge.exchangeId(), edge.edge(), edge.fromStage(), edge.toStage(),
          edge.outputStagePort(), edge.inputStagePort(),
          operator.stageId().equals(edge.toStage()) ? ExecutionPlan.Mode.KEY_BY : ExecutionPlan.Mode.REBALANCE,
          target.demands().partition(), target.demands().orderingProfile());
    }).toList();
    return new ExecutionPlan(source.rules(), source.graphFingerprint(), source.planningInputFingerprint(),
        PlanningFingerprint.of("control-time-frame-fixture", List.of(source.planFingerprint(), bounded)), nodes, stages, exchanges,
        source.terminals());
  }

  private static String recoverInNewProcess(Path configuration, Actor actor, Row row, Binding binding, Path temp)
      throws Exception {
    var out = temp.resolve("time-recovery.log");
    var request = temp.resolve("binding.json");
    Files.writeString(request, WorkerPreparationCodec.write(binding));
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var process = new ProcessBuilder(java, "-Dfile.encoding=UTF-8",
        "-Dwp17.local-database=" + Boolean.getBoolean("wp17.local-database"), "-cp", System.getProperty("java.class.path"),
        TimeFrameRecoveryProcess.class.getName(), configuration.toString(), actor.spaceId(), row.requestId(),
        request.toString()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
    try {
      assertTrue(process.waitFor(40, TimeUnit.SECONDS));
      assertEquals(0, process.exitValue(), () -> read(out));
      return read(out).lines().filter(line -> line.startsWith("TIME_EXECUTION_RECOVERED")).findFirst().orElseThrow();
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private static String read(Path path) {
    try { return Files.readString(path); }
    catch (java.io.IOException missing) { throw new java.io.UncheckedIOException(missing); }
  }
}
