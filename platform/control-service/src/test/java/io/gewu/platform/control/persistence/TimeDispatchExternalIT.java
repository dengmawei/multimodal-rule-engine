package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.domain.InputProgress.AnalysisRange;
import io.gewu.platform.control.domain.InputProgress.ContinuousPolicy;
import io.gewu.platform.control.domain.InputProgress.Dependency;
import io.gewu.platform.control.domain.InputProgress.Partition;
import io.gewu.platform.control.domain.InputProgress.RegistrationRequest;
import io.gewu.platform.control.domain.InputProgress.Request;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Command;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.Spec;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.StageExchange;
import io.gewu.platform.control.domain.TimeDelivery;
import io.gewu.platform.control.domain.TimeExecution.Checkpoint;
import io.gewu.platform.control.domain.TimeExecution.Confirmation;
import io.gewu.platform.control.domain.TimeExecution.Issued;
import io.gewu.platform.control.domain.TimeRecovery.Branch;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionFrame.Emission;
import io.gewu.platform.plan.ExecutionFrame.LaneProgress;
import io.gewu.platform.plan.ExecutionFrame.OutputKind;
import io.gewu.platform.plan.ExecutionFrame.Progress;
import io.gewu.platform.plan.ExecutionFrame.WatermarkStep;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.TimeDataBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class TimeDispatchExternalIT {
  @Test @Timeout(180)
  void kafkaCompactionReleasesSourcesBeforeResumableFramePruning() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      for (String migration : List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V025__task_time_source_retention.sql",
          "V026__task_time_replay_checkpoint.sql", "V040__task_kafka_source_checkpoint.sql",
          "V041__task_kafka_source_key_budget.sql",
          "V043__task_time_source_segment_seal.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var runtime = TimeExecutionExternalIT.runtime(database);
      var frames = runtime.sessions().getMapper(TimeExecutionMapper.class);
      var store = kafkaStore(runtime);
      var actor = TimeInputExternalIT.actor("kafka-compaction-" + UUID.randomUUID());
      var plan = TimeContinuousSourceExternalIT.continuousPlan();
      var command = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var run = store.fix(actor, store.accept(actor, command), Spec.from(command, ExecutionPlanCodec.freeze(plan)));
      var partition = new KafkaIngress.Partition("cluster", "compaction-topic", "batch-compaction", 0);
      var registration = new KafkaIngress.Registration(new Revision("1"), List.of(new KafkaIngress.Start(partition, 0)),
          null, new ContinuousPolicy(17, 17));
      var cursor = store.registerKafkaIngress(actor, run, registration).get(0);
      var lane = new Dependency(partition.sourceId(), cursor.laneId(), 1);
      runtime.openFixture(actor, run);

      var records = java.util.stream.IntStream.range(0, 17)
          .mapToObj(offset -> new KafkaIngress.PolledRecord(offset, null, dataFor(lane, offset + 1, "D" + offset))).toList();
      assertEquals(17, store.acceptKafkaBatch(actor, run, partition, 0, records).admitted());
      for (int index = 0; index < 16; index++) {
        commitAndConfirm(store, actor, run, store.issueTimeFrame(actor, run), null, List.of());
      }
      var finalWork = store.issueTimeFrame(actor, run);
      var finalFrame = ExecutionFrame.of(finalWork.work().round(), 1, List.of(), List.of(),
          finalWork.work().inputProgress(), null, List.of());
      store.commitTimeFrame(actor, run, finalWork.work(), finalFrame, finalWork.permit());
      assertEquals("TIME_RETENTION_CHECKPOINT_PENDING", assertThrows(RunStartException.class,
          () -> store.compactKafkaInputUnderPressure(actor, run)).code());
      assertTrue(frames.checkpoints(run.operationId()).isEmpty());
      assertEquals(17, store.readTimeInput(actor, run).lanes().get(0).admitted());
      store.confirmTimeFrame(actor, run, finalWork.work().round().binding(), finalFrame.reference());

      assertTrue(store.compactKafkaInputUnderPressure(actor, run));
      assertEquals(17, store.readTimeInput(actor, run).lanes().get(0).settled());
      var established = frames.checkpoints(run.operationId());
      assertEquals(17, established.size());
      assertTrue(established.stream().allMatch(checkpoint -> checkpoint.baseSeq() == 1 && checkpoint.reclaimedSeq() == 0));

      var input = new MyBatisTimeInput(runtime.sessions().getMapper(TimeInputMapper.class));
      var execution = new MyBatisTimeExecution(frames, input, null, false);
      assertEquals(17, input.retention(run).lanes().get(0).releasedThrough());
      var heads = frames.stageHeads(run.operationId(), established.get(0).stageId());
      var digest = execution.recoveryDigest(run, execution.recoveryMaterial(run, heads).processed());
      assertEquals(17L, execution.checkpointSettled(run).get(lane.laneId()));

      var fault = mock(TimeExecutionMapper.class, delegatesTo(frames));
      doReturn(0).when(fault).markFramesReclaimed(argThat(base -> base.unitId().equals(established.get(1).unitId())));
      assertEquals("TIME_EXECUTION_ATOMIC_WRITE_FAILED", assertThrows(IllegalStateException.class,
          () -> kafkaStore(runtime, fault).pruneKafkaReplayFrames(actor, run)).getMessage());
      assertTrue(frames.checkpoints(run.operationId()).stream().allMatch(base -> base.reclaimedSeq() == 0));

      var reopened = kafkaStore(runtime);
      assertEquals(16, reopened.pruneKafkaReplayFrames(actor, run));
      assertEquals(16L, frames.checkpoints(run.operationId()).stream().filter(base -> base.reclaimedSeq() == 1).count());
      assertEquals(1, kafkaStore(runtime).pruneKafkaReplayFrames(actor, run));
      assertEquals(0, reopened.pruneKafkaReplayFrames(actor, run));

      var prunedHeads = frames.stageHeads(run.operationId(), established.get(0).stageId());
      assertEquals(digest, execution.recoveryDigest(run, execution.recoveryMaterial(run, prunedHeads).processed()));
      assertEquals(17, input.retention(run).lanes().get(0).releasedThrough());

      var firstBases = frames.checkpoints(run.operationId());
      var next = java.util.stream.IntStream.range(17, 34)
          .mapToObj(offset -> new KafkaIngress.PolledRecord(offset, null,
              dataFor(lane, offset + 1, offset == 17 ? "D0" : "D" + offset))).toList();
      assertEquals(17, store.acceptKafkaBatch(actor, run, partition, 17, next).admitted());

      var modifiedWork = store.issueTimeFrame(actor, run);
      String modifiedUnit = modifiedWork.work().round().binding().unitId().value();
      commitAndConfirm(store, actor, run, modifiedWork, null, List.of());
      for (int index = 1; index < next.size(); index++) {
        commitAndConfirm(store, actor, run, store.issueTimeFrame(actor, run), null, List.of());
      }

      var original = firstBases.stream().filter(base -> !base.unitId().equals(modifiedUnit)).findFirst().orElseThrow();
      var changedBase = firstBases.stream().filter(base -> base.unitId().equals(modifiedUnit)).findFirst().orElseThrow();
      assertTrue(frames.hasFramesAfterCheckpoints(run.operationId(), List.of(changedBase)));
      assertFalse(frames.hasFramesAfterCheckpoints(run.operationId(), List.of(original)));

      var storedOriginal = frames.checkpoint(run.operationId(), original.stageId(), original.unitId());
      var corrupted = new Checkpoint(
          original.operationId(), original.stageId(), original.unitId(), original.baseSeq(),
          original.ownerEpoch(), original.branchId(), original.coveredBytes(), original.reclaimedSeq(),
          storedOriginal.payload() + " ", original.digest());
      var corruptRead = mock(TimeExecutionMapper.class, delegatesTo(frames));
      doAnswer(call -> frames.checkpointCandidates(call.getArgument(0), call.getArgument(1)).stream()
          .map(base -> base.unitId().equals(original.unitId()) ? corrupted : base).toList())
          .when(corruptRead).checkpointCandidates(eq(run.operationId()), anyList());
      assertEquals("TIME_EXECUTION_CHECKPOINT_DIGEST_MISMATCH", assertThrows(RunStartException.class,
          () -> kafkaStore(runtime, corruptRead).compactKafkaInputUnderPressure(actor, run)).code());
      assertEquals(firstBases, frames.checkpoints(run.operationId()));
      assertEquals(17, input.retention(run).lanes().get(0).releasedThrough());

      // 在测试运行留下异常分支，批量探针必须回退到原逐 Unit 链校验。
      var invalidBranch = new Branch(run.operationId(), original.stageId(), original.unitId(),
          "fault-" + UUID.randomUUID(), original.branchId(), original.baseSeq(),
          "sha256:" + "0".repeat(64), original.ownerEpoch() + 1, "fixture-branch");
      assertEquals(1, frames.insertBranch(invalidBranch));
      assertTrue(frames.hasBranchesAfterCheckpoints(run.operationId(), List.of(original)));
      assertEquals("TIME_EXECUTION_RECOVERY_BRANCH_MISMATCH", assertThrows(RunStartException.class,
          () -> store.compactKafkaInputUnderPressure(actor, run)).code());
      assertEquals(17, input.retention(run).lanes().get(0).releasedThrough());
      assertEquals(firstBases, frames.checkpoints(run.operationId()));
      assertEquals(1, frames.deleteBranchesThrough(new Checkpoint(run.operationId(), original.stageId(), original.unitId(),
          original.baseSeq(), invalidBranch.ownerEpoch(), invalidBranch.branchId(), original.coveredBytes(),
          original.reclaimedSeq(), storedOriginal.payload(), original.digest())));

      var observed = mock(TimeExecutionMapper.class, delegatesTo(frames));
      assertTrue(kafkaStore(runtime, observed).compactKafkaInputUnderPressure(actor, run));
      verify(observed, times(17)).saveCheckpoint(any());
      verify(observed).checkpointCandidates(eq(run.operationId()), argThat(group -> group.size() == 16));
      verify(observed).hasFramesAfterCheckpoints(eq(run.operationId()), argThat(bases -> bases.size() == 16));
      verify(observed).hasBranchesAfterCheckpoints(eq(run.operationId()), argThat(bases -> bases.size() == 16));
      var stableUnits = firstBases.stream().map(base -> base.unitId()).filter(unit -> !unit.equals(modifiedUnit)).toList();
      verify(observed, never()).framesAfter(argThat(head -> stableUnits.contains(head.unitId())), eq(1L), anyInt());
      verify(observed, never()).branchesFrom(eq(run.operationId()), anyString(),
          argThat(stableUnits::contains), eq(1L), anyLong());
      var updatedBases = frames.checkpoints(run.operationId());
      assertEquals(33, updatedBases.size());
      assertTrue(updatedBases.containsAll(firstBases.stream().filter(base -> !base.unitId().equals(modifiedUnit)).toList()));
      var expandedBase = frames.checkpoint(run.operationId(), modifiedWork.work().round().binding().stageId().value(),
          modifiedUnit);
      assertEquals(2, expandedBase.baseSeq());
      assertEquals(1, expandedBase.reclaimedSeq());
      assertEquals(34, input.retention(run).lanes().get(0).releasedThrough());
      assertEquals(34L, execution.checkpointSettled(run).get(lane.laneId()));
    }
  }

  private static MyBatisRunStartStore kafkaStore(TimeExecutionExternalIT.RuntimeFixture runtime) {
    return kafkaStore(runtime, runtime.sessions().getMapper(TimeExecutionMapper.class));
  }

  private static MyBatisRunStartStore kafkaStore(TimeExecutionExternalIT.RuntimeFixture runtime, TimeExecutionMapper frames) {
    return new MyBatisRunStartStore(runtime.runMapper(), runtime.transactions(), Clock.systemUTC(), null,
        SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
        runtime.sessions().getMapper(TimeInputMapper.class), frames, null, null, StageExchange.MAX_RETAINED_RECORDS,
        null, null, null, frames, null, null, false, runtime.sessions().getMapper(KafkaIngressMapper.class));
  }

  @Test @Timeout(120)
  void emptyKafkaOutboxDoesNotLockRunAndTheNextPollClaimsTheDurableHead() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      for (String migration : List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V021__task_time_input_observation.sql", "V023__task_time_delivery.sql",
          "V025__task_time_source_retention.sql", "V026__task_time_replay_checkpoint.sql",
          "V040__task_kafka_source_checkpoint.sql", "V041__task_kafka_source_key_budget.sql",
          "V043__task_time_source_segment_seal.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var runtime = TimeExecutionExternalIT.runtime(database);
      var runs = mock(RunStartMapper.class, delegatesTo(runtime.runMapper()));
      var frames = runtime.sessions().getMapper(TimeExecutionMapper.class);
      var delivery = runtime.sessions().getMapper(TimeDeliveryMapper.class);
      var original = TimeContinuousSourceExternalIT.continuousPlan();
      var nodes = original.nodes().stream().map(node -> node.role() == ExecutionPlan.Role.SINK
          ? new ExecutionPlan.NodeSpec(node.resolved(), node.catalogGeneration(), node.validationAttempt(), node.role(),
              new ExecutionPlan.Connector(new Identity(SampleDelivery.CONNECTOR_PROFILE), node.connector().descriptorDigest()),
              node.resourceContextFingerprint(), node.resourceSnapshots())
          : node).toList();
      var plan = new ExecutionPlan(original.rules(), original.graphFingerprint(), original.planningInputFingerprint(),
          original.planFingerprint(), nodes, original.stages(), original.exchanges(), original.terminals());
      var target = new SampleDelivery.Target("receipt-target", plan.planFingerprint().value());
      var store = new MyBatisRunStartStore(runs, runtime.transactions(), Clock.systemUTC(), target,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          runtime.sessions().getMapper(TimeInputMapper.class), frames, delivery, null, StageExchange.MAX_RETAINED_RECORDS,
          null, null, null, frames, null, null, false, runtime.sessions().getMapper(KafkaIngressMapper.class));
      var actor = TimeInputExternalIT.actor("kafka-outbox-" + UUID.randomUUID());
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var partition = new KafkaIngress.Partition("cluster", "topic-id", "outbox-fixture", 0);
      var registration = new KafkaIngress.Registration(new Revision("1"), List.of(new KafkaIngress.Start(partition, 0)),
          null, new ContinuousPolicy(16, 64));
      var cursor = store.registerKafkaIngress(actor, row, registration).get(0);
      var lane = new Dependency(partition.sourceId(), cursor.laneId(), 1);
      runtime.openFixture(actor, row);
      runtime.transactions().executeWithoutResult(status -> {
        var run = runtime.runMapper().lock(actor, row.requestId());
        new MyBatisTimeDelivery(runtime.runMapper(), frames, delivery, target).bind(run);
      });

      clearInvocations(runs);
      assertNull(store.claimKafkaDelivery(actor, row, target));
      verify(runs, never()).lock(actor, row.requestId());

      var data = dataFor(lane, 1, "D1");
      store.acceptKafkaIngress(actor, row, partition, 0, 0, null, data);
      var issued = store.issueTimeFrame(actor, row);
      var codec = new AppendEventJsonCodec();
      var output = new EventRecord(new Identity("first-window"), codec.decode(data.eventPayload()).value(), java.util.Map.of());
      var frame = ExecutionFrame.of(issued.work().round(), 1, List.of(), List.of(), issued.work().inputProgress(), null,
          List.of(new Emission(output.eventId(), new Identity("out"), OutputKind.DATA, null, codec.encode(output))));
      var binding = issued.work().round().binding();
      store.commitTimeFrame(actor, row, issued.work(), frame, issued.permit());
      store.confirmTimeFrame(actor, row, binding, frame.reference());
      store.captureTimeFrame(actor, row, new Confirmation(binding, frame.reference()));

      clearInvocations(runs);
      var claim = store.claimKafkaDelivery(actor, row, target);
      assertTrue(claim.putAllowed());
      assertEquals(output.eventId().value(), claim.work().effect().effectId());
      verify(runs).lock(actor, row.requestId());
      var repeat = store.claimKafkaDelivery(actor, row, target);
      assertFalse(repeat.putAllowed());
      assertEquals(TimeDelivery.State.UNKNOWN, repeat.work().effect().state());
      assertEquals(claim.work().effect().attemptId(), repeat.work().effect().attemptId());
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true}) @Timeout(120)
  void kafkaBatchSignsOnlyTheDistinctDataPrefixAndSettlesItInOrder(boolean alreadyCommittedPrefix) throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      for (String migration : List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V021__task_time_input_observation.sql",
          "V025__task_time_source_retention.sql", "V026__task_time_replay_checkpoint.sql",
          "V040__task_kafka_source_checkpoint.sql", "V041__task_kafka_source_key_budget.sql",
          "V043__task_time_source_segment_seal.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var runtime = TimeExecutionExternalIT.runtime(database);
      var frames = mock(TimeExecutionMapper.class, delegatesTo(runtime.sessions().getMapper(TimeExecutionMapper.class)));
      var originalInputs = runtime.sessions().getMapper(TimeInputMapper.class);
      var inputs = mock(TimeInputMapper.class, delegatesTo(originalInputs));
      var runs = mock(RunStartMapper.class, delegatesTo(runtime.runMapper()));
      var store = new MyBatisRunStartStore(runs, runtime.transactions(), Clock.systemUTC(), null,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          inputs, frames, null, null, StageExchange.MAX_RETAINED_RECORDS,
          null, null, null, frames, null, null, false, runtime.sessions().getMapper(KafkaIngressMapper.class));
      var actor = TimeInputExternalIT.actor("kafka-data-batch-" + UUID.randomUUID());
      var plan = TimeContinuousSourceExternalIT.continuousPlan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var partition = new KafkaIngress.Partition("cluster", "topic-id", "batch-fixture", 0);
      var registration = new KafkaIngress.Registration(new Revision("1"), List.of(new KafkaIngress.Start(partition, 0)),
          null, new ContinuousPolicy(5, 5));
      var cursor = store.registerKafkaIngress(actor, row, registration).get(0);
      var lane = new Dependency(partition.sourceId(), cursor.laneId(), 1);
      runtime.openFixture(actor, row);

      var secondForSameDevice = dataFor(lane, 2, "D1");
      var repeatedIdentity = assertThrows(KafkaIngress.BatchRejected.class, () -> store.acceptKafkaBatch(actor, row, partition,
          0, List.of(new KafkaIngress.PolledRecord(0, null, dataFor(lane, 1, "D1")),
              new KafkaIngress.PolledRecord(1, null, secondForSameDevice),
              new KafkaIngress.PolledRecord(2, null, secondForSameDevice))));
      assertEquals(2, repeatedIdentity.prefixLength());
      assertEquals("TIME_INPUT_EVENT_ID_ALREADY_BOUND", repeatedIdentity.reason().code());
      verify(inputs, never()).insertSourceKey(eq(row.operationId()), anyString());
      verify(inputs, never()).insertMaterial(any());
      verify(inputs, never()).insertSourceKeys(anyString(), anyList());
      verify(inputs, never()).insertMaterials(anyList());
      assertEquals(cursor, store.readKafkaIngress(actor, row).get(0));
      assertEquals(0, originalInputs.sourceKeyCount(row.operationId()));

      var validRecords = List.of(new KafkaIngress.PolledRecord(0, null, dataFor(lane, 1, "D1")),
          new KafkaIngress.PolledRecord(1, null, dataFor(lane, 2, "D2")));
      var initialJournal = originalInputs.retentionLanes(row.operationId()).get(0);
      doAnswer(call -> {
        assertEquals(2, originalInputs.insertMaterials(call.getArgument(0)));
        return 1;
      }).when(inputs).insertMaterials(anyList());
      assertEquals("TIME_INPUT_ATOMIC_WRITE_FAILED", assertThrows(IllegalStateException.class,
          () -> store.acceptKafkaBatch(actor, row, partition, 0, validRecords)).getMessage());
      assertEquals(cursor, store.readKafkaIngress(actor, row).get(0));
      assertEquals(0, originalInputs.sourceKeyCount(row.operationId()));
      assertNull(originalInputs.materialAt(row.operationId(), lane.laneId(), 1));
      assertNull(originalInputs.materialAt(row.operationId(), lane.laneId(), 2));
      assertEquals(initialJournal, originalInputs.retentionLanes(row.operationId()).get(0));
      doAnswer(call -> originalInputs.insertMaterials(call.getArgument(0))).when(inputs).insertMaterials(anyList());

      clearInvocations(inputs);
      var accepted = store.acceptKafkaBatch(actor, row, partition, 0, validRecords);
      assertEquals(2, accepted.admitted());
      assertEquals(2, accepted.checkpoint().nextOffset());
      verify(inputs).materialsByDelivery(eq(row.operationId()), argThat(ids -> ids.size() == 2));
      verify(inputs).boundEventIds(eq(row.operationId()), argThat(ids -> ids.size() == 2));
      verify(inputs).knownSourceKeys(eq(row.operationId()), argThat(keys -> keys.size() == 2));
      verify(inputs).insertSourceKeys(eq(row.operationId()), argThat(keys -> keys.size() == 2));
      verify(inputs).insertMaterials(argThat(materials -> materials.size() == 2));
      verify(inputs, never()).insertSourceKey(anyString(), anyString());
      verify(inputs, never()).insertMaterial(any());
      verify(inputs, never()).material(eq(row.operationId()), anyString());
      verify(inputs, never()).materialForEvent(eq(row.operationId()), anyString());
      verify(inputs, never()).knownSourceKey(eq(row.operationId()), anyString());
      verify(inputs).binding(row.operationId());
      verify(inputs).lane(row.operationId(), lane.laneId());
      verify(inputs).continuousPolicy(row.operationId());
      verify(inputs).lanes(row.operationId());
      verify(inputs).retentionLanes(row.operationId());
      verify(inputs).advanceAdmission(any(), any());
      verify(inputs).advanceAdmission(argThat(before -> before.admitted() == 0),
          argThat(after -> after.admitted() == 2));
      verify(inputs).advanceAdmittedPrefix(any(), anyString());

      var storedIdentity = assertThrows(KafkaIngress.BatchRejected.class, () -> store.acceptKafkaBatch(actor, row, partition,
          2, List.of(new KafkaIngress.PolledRecord(2, null, dataFor(lane, 3, "D3")),
              new KafkaIngress.PolledRecord(3, null, dataFor(lane, 2, "D2")))));
      assertEquals(1, storedIdentity.prefixLength());
      assertEquals("TIME_INPUT_EVENT_ID_ALREADY_BOUND", storedIdentity.reason().code());
      assertEquals(accepted.checkpoint(), store.readKafkaIngress(actor, row).get(0));
      assertEquals(2, originalInputs.sourceKeyCount(row.operationId()));

      var water = InputProgressTest.input(lane, 4, Kind.WATERMARK, 60).input().watermark();
      var codec = new AppendEventJsonCodec();
      var event = codec.decode(dataFor(lane, 3, "D1").eventPayload());
      var group = new TextValue("G".repeat(24_000));
      var largeRecord = new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
          new ObjectValue(Map.of("groupId", group)), event.quality(), event.change());
      var largeBody = KafkaIngress.Body.data(codec.encode(new EventRecord(event.eventId(), largeRecord, event.trace())));
      var mixedBatch = List.of(new KafkaIngress.PolledRecord(2, null, largeBody),
          new KafkaIngress.PolledRecord(3, null, new KafkaIngress.Body(Kind.WATERMARK, water, null)));
      var admittedPrefix = originalInputs.retentionLanes(row.operationId()).get(0);
      doReturn(0).when(inputs).advanceAdmittedPrefix(any(), anyString());
      assertEquals("TIME_INPUT_ATOMIC_WRITE_FAILED", assertThrows(IllegalStateException.class,
          () -> store.acceptKafkaBatch(actor, row, partition, 2, mixedBatch)).getMessage());
      assertEquals(2, store.readKafkaIngress(actor, row).get(0).nextOffset());
      assertEquals(2, store.readTimeInput(actor, row).lanes().get(0).admitted());
      assertEquals(admittedPrefix, originalInputs.retentionLanes(row.operationId()).get(0));
      doAnswer(call -> originalInputs.advanceAdmittedPrefix(call.getArgument(0), call.getArgument(1)))
          .when(inputs).advanceAdmittedPrefix(any(), anyString());
      clearInvocations(inputs);
      assertEquals(4, store.acceptKafkaBatch(actor, row, partition, 2, mixedBatch).checkpoint().nextOffset());
      verify(inputs, times(2)).insertMaterial(any());
      verify(inputs, never()).insertMaterials(anyList());
      assertEquals(largeBody.eventPayload(), originalInputs.materialAt(row.operationId(), lane.laneId(), 3)
          .request().input().eventPayload());
      assertEquals(60_000L, store.readTimeInput(actor, row).lanes().get(0).admittedWatermarkMillis());
      var rejected = assertThrows(KafkaIngress.BatchRejected.class, () -> store.acceptKafkaBatch(actor, row, partition, 4,
          List.of(new KafkaIngress.PolledRecord(4, null, dataFor(lane, 5, "D3")),
              new KafkaIngress.PolledRecord(5, null, dataFor(lane, 6, "D4")))));
      assertEquals(1, rejected.prefixLength());
      assertEquals("TIME_INPUT_RETENTION_QUOTA", rejected.reason().code());
      assertEquals(4, store.readKafkaIngress(actor, row).get(0).nextOffset());
      assertEquals(4, store.readTimeInput(actor, row).lanes().get(0).admitted());
      store.acceptKafkaIngress(actor, row, partition, 4, 4, null, dataFor(lane, 5, "D3"));

      clearInvocations(frames);
      var batch = store.issueKafkaTimeBatch(actor, row, 8);
      assertEquals(List.of(1L, 2L), batch.stream().map(item -> item.work().round().input().position().laneSequence()).toList());
      verify(frames, never()).stageHeads(any(), any());
      verify(frames, never()).head(any(), any(), any());
      verify(frames).unitHeads(eq(row.operationId()), any(),
          eq(batch.stream().map(item -> item.work().round().binding().unitId().value()).toList()));
      assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());
      assertEquals(batch.get(0).work(), store.issueTimeFrame(actor, row).work());

      var second = batch.get(1);
      var early = ExecutionFrame.of(second.work().round(), 1, List.of(), List.of(), second.work().inputProgress(), null, List.of());
      assertEquals("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER", assertThrows(RunStartException.class,
          () -> store.commitTimeFrame(actor, row, second.work(), early, second.permit())).code());
      assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());

      var first = batch.get(0);
      var firstFrame = ExecutionFrame.of(first.work().round(), 1, List.of(), List.of(), first.work().inputProgress(),
          null, List.of());
      var candidates = new io.gewu.platform.plan.TimeDataBatch.Result(List.of(firstFrame, early));
      if (!alreadyCommittedPrefix) {
        verifyKafkaPauseFence(store, actor, row, batch, candidates,
            () -> store.acceptKafkaIngress(actor, row, partition, 5, 5, null, dataFor(lane, 6, "D4")));
      }
      var invalid = new io.gewu.platform.control.domain.TimeExecution.Issued(second.work(), first.permit(), false, null);
      assertEquals("TIME_EXECUTION_COMMIT_PERMIT_MISMATCH", assertThrows(RunStartException.class,
          () -> store.commitKafkaStateBatch(actor, row, List.of(first, invalid), candidates)).code());
      assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());
      assertNotNull(store.issueTimeFrame(actor, row).work());

      doReturn(0).when(inputs).advanceSettlement(any(), any());
      assertThrows(IllegalStateException.class, () -> store.commitKafkaStateBatch(actor, row, batch, candidates));
      assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());
      assertEquals(first.work(), store.issueTimeFrame(actor, row).work());
      doAnswer(call -> originalInputs.advanceSettlement(call.getArgument(0), call.getArgument(1)))
          .when(inputs).advanceSettlement(any(), any());

      int initialSettlement = alreadyCommittedPrefix ? 1 : 0;
      if (alreadyCommittedPrefix) {
        store.commitTimeFrame(actor, row, first.work(), firstFrame, first.permit());
        assertEquals(initialSettlement, store.readTimeInput(actor, row).lanes().get(0).settled());
      }

      clearInvocations(inputs);
      clearInvocations(runs);
      store.commitKafkaStateBatch(actor, row, batch, candidates);
      verify(runs).lock(actor, row.requestId());
      verify(inputs).sourceSegment(row.operationId(), lane.laneId(), initialSettlement, 2, 2 - initialSettlement);
      verify(inputs, never()).materialAt(any(), any(), anyLong());
      verify(inputs).advanceSettlement(argThat(before -> before.settled() == initialSettlement),
          argThat(after -> after.settled() == 2));
      assertEquals(2, store.readTimeInput(actor, row).lanes().get(0).settled());

      clearInvocations(inputs);
      store.commitKafkaStateBatch(actor, row, batch, candidates);
      verify(inputs, never()).sourceSegment(any(), any(), anyLong(), anyLong(), anyInt());
      verify(inputs, never()).advanceSettlement(any(), any());

      clearInvocations(frames);
      assertNotNull(store.issueKafkaTimeBatch(actor, row, 8).get(0).committed(),
          "提交成功后仍须从原持久帧恢复确认");
      verify(frames).stageHeads(eq(row.operationId()), any());
      clearInvocations(runs);
      store.confirmKafkaStateBatch(actor, row, candidates);
      verify(runs).lock(actor, row.requestId());
      var beforeWatermark = store.issueKafkaTimeBatch(actor, row, 8);
      assertEquals(1, beforeWatermark.size());
      assertEquals(3, beforeWatermark.get(0).work().round().input().position().laneSequence());
      commitAndConfirm(store, actor, row, beforeWatermark.get(0), null, List.of());
      clearInvocations(frames);
      var watermark = store.issueKafkaTimeBatch(actor, row, 8);
      assertEquals(1, watermark.size());
      assertEquals(Kind.WATERMARK, watermark.get(0).work().round().kind());
      verify(frames).stageHeads(eq(row.operationId()), any());
      assertEquals(3, store.readTimeInput(actor, row).lanes().get(0).settled());

      if (!alreadyCommittedPrefix) {
        // 模拟新会话已取得归属。批次中只要一个 Unit 换主，旧路由和提交就必须同时失效。
        var bindings = batch.stream().map(item -> item.work().round().binding()).toList();
        runtime.transactions().executeWithoutResult(status -> {
          var active = runtime.runMapper().lock(actor, row.requestId());
          var owner = runtime.runMapper().unitAssignment(active, bindings.get(1).unitId().value());
          assertEquals(1, runtime.runMapper().fenceUnitAssignment(owner));
          var revoked = runtime.runMapper().unitAssignment(active, owner.unitId());
          var replacement = new Assignment(owner.operationId(), owner.stageId(), owner.unitId(), "other-replica",
              "other-worker", "other-session", UUID.randomUUID().toString(), owner.ownerEpoch() + 1,
              revoked.assignmentRevision() + 1, UUID.randomUUID().toString(), Assignment.ARMED);
          assertEquals(1, runtime.runMapper().rearmAssignment(revoked, replacement));
        });
        assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
            () -> store.readTimeBatchRoute(actor, row, bindings)).code());
        assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
            () -> store.commitKafkaStateBatch(actor, row, batch, candidates)).code());
        assertEquals(3, store.readTimeInput(actor, row).lanes().get(0).settled());
      }
    }
  }

  private static void verifyKafkaPauseFence(MyBatisRunStartStore store, Actor actor, Row row, List<Issued> batch,
      TimeDataBatch.Result candidates, Runnable acceptAfterPause) {
    var bindings = batch.stream().map(item -> item.work().round().binding()).toList();
    var before = store.readTimeBatchRoute(actor, row, bindings).gate();
    store.changeTimePause(actor, row, before.revision(), row.runSpecFingerprint(), true);
    var paused = store.readKafkaRunGate(actor, row);

    assertEquals(Gate.PAUSED, paused.mode());
    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
        () -> store.readTimeBatchRoute(actor, row, bindings)).code());
    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", assertThrows(RunStartException.class,
        () -> store.commitKafkaStateBatch(actor, row, batch, candidates)).code());
    assertEquals("TIME_INPUT_GATE_CLOSED", assertThrows(RunStartException.class, acceptAfterPause::run).code());
    assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());
    store.changeTimePause(actor, row, paused.revision(), row.runSpecFingerprint(), false);
  }

  private static KafkaIngress.Body dataFor(Dependency lane, long position, String device) {
    Request input = TimeInputExternalIT.data(lane, position, "data-for-" + position);
    var codec = new AppendEventJsonCodec();
    var event = codec.decode(input.input().eventPayload());
    var value = event.value();
    var record = new OutputRecord(value.recordKind(), new TextValue(device), value.eventTime(),
        value.payload(), value.quality(), value.change());
    return KafkaIngress.Body.data(codec.encode(new EventRecord(event.eventId(), record, event.trace())));
  }

  @ParameterizedTest @ValueSource(booleans = {false, true}) @Timeout(120)
  void kafkaCaptureRecoveryUsesDurableProgressAndKeepsTheLegacyScan(boolean continuous) throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      for (String migration : List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V020__task_time_analysis.sql", "V021__task_time_input_observation.sql",
          "V025__task_time_source_retention.sql", "V026__task_time_replay_checkpoint.sql",
          "V040__task_kafka_source_checkpoint.sql", "V041__task_kafka_source_key_budget.sql",
          "V043__task_time_source_segment_seal.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var runtime = TimeExecutionExternalIT.runtime(database);
      var frames = mock(TimeExecutionMapper.class, delegatesTo(runtime.sessions().getMapper(TimeExecutionMapper.class)));
      var runs = mock(RunStartMapper.class, delegatesTo(runtime.runMapper()));
      var store = new MyBatisRunStartStore(runs, runtime.transactions(), Clock.systemUTC(), null,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          runtime.sessions().getMapper(TimeInputMapper.class), frames, null, null, StageExchange.MAX_RETAINED_RECORDS,
          null, null, null, frames, null, null, false, runtime.sessions().getMapper(KafkaIngressMapper.class));
      var actor = TimeInputExternalIT.actor("kafka-pending-captures-" + UUID.randomUUID());
      var plan = continuous ? TimeContinuousSourceExternalIT.continuousPlan() : TimeExecutionExternalIT.plan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var partition = new KafkaIngress.Partition("cluster", "topic-id", "pending-captures", 0);
      var registration = new KafkaIngress.Registration(new Revision("1"), List.of(new KafkaIngress.Start(partition, 0)),
          null, continuous ? new ContinuousPolicy(16, 64) : null);
      var cursor = store.registerKafkaIngress(actor, row, registration).get(0);
      var dependency = new Dependency(partition.sourceId(), cursor.laneId(), 1);
      runtime.openFixture(actor, row);
      clearInvocations(frames, runs);
      assertTrue(store.pendingKafkaCaptures(actor, row).isEmpty());
      if (continuous) {
        assertEquals(new io.gewu.platform.control.domain.TimeExecution.EffectProgress(0, 0, 0),
            runtime.sessions().getMapper(TimeExecutionMapper.class).effectProgress(row.operationId()));
        verify(runs, never()).lock(actor, row.requestId());
        verify(frames, never()).dataEmissionFrames(any(), any(), any(), anyInt());
      } else {
        verify(runs).lock(actor, row.requestId());
      }

      var codec = new AppendEventJsonCodec();
      for (int offset = 0; offset < 2; offset++) {
        var data = TimeInputExternalIT.data(dependency, offset + 1, "capture-input-" + offset);
        store.acceptKafkaIngress(actor, row, partition, offset, offset, null, KafkaIngress.Body.data(data.input().eventPayload()));
        var issued = store.issueTimeFrame(actor, row);
        var work = issued.work();
        var effectId = new Identity("capture-effect-" + offset);
        String payload = codec.encode(new EventRecord(effectId, codec.decode(data.input().eventPayload()).value(),
            java.util.Map.of()));
        var emission = new Emission(effectId, new Identity("out"), OutputKind.DATA, null, payload);
        var frame = ExecutionFrame.of(work.round(), offset + 1L, List.of(), List.of(), work.inputProgress(), null,
            List.of(emission));
        var proof = new Confirmation(work.round().binding(), frame.reference());
        store.commitTimeFrame(actor, row, work, frame, issued.permit());

        assertTrue(store.pendingKafkaCaptures(actor, row).isEmpty(), "未达到 R 的输出仍不允许捕获");
        store.confirmTimeFrame(actor, row, proof.binding(), proof.frame());
        if (continuous && offset == 0) {
          var durable = runtime.sessions().getMapper(TimeExecutionMapper.class);
          var progress = durable.effectProgress(row.operationId());
          store.registerKafkaIngress(actor, row, registration);
          assertEquals(progress, durable.effectProgress(row.operationId()));
          // 模拟读取历史运行时没有持久账目。继续从原 R 帧查回，不依赖新登记初始化。
          doReturn(null).when(frames).effectProgress(row.operationId());
          assertEquals(List.of(proof), store.pendingKafkaCaptures(actor, row));
          doAnswer(call -> durable.effectProgress(call.getArgument(0))).when(frames).effectProgress(row.operationId());
        }
        assertEquals(List.of(proof), store.pendingKafkaCaptures(actor, row), "达到 R 的未捕获帧必须仍能发现");
        assertEquals(1, store.captureTimeFrame(actor, row, proof).effects());

        clearInvocations(frames, runs);
        assertTrue(store.pendingKafkaCaptures(actor, row).isEmpty());
        if (continuous) {
          verify(frames).effectProgress(row.operationId());
          verify(frames, never()).dataEmissionFrames(any(), any(), any(), anyInt());
          verify(runs, never()).assignments(any());
          verify(runs, never()).lock(actor, row.requestId());
        } else {
          verify(frames, atLeastOnce()).dataEmissionFrames(eq(row.operationId()), any(), any(), anyInt());
        }
      }
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true}) @Timeout(120)
  void dispatchUsesOneReadOfTheStageHeadsAndRediscoversAnUnconfirmedFrame(boolean continuous) throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var source = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(source);
      TimeInputExternalIT.applyMigration(source, "V018__task_time_execution.sql");
      TimeInputExternalIT.applyMigration(source, "V021__task_time_input_observation.sql");
      if (continuous) {
        TimeInputExternalIT.applyMigration(source, "V025__task_time_source_retention.sql");
        TimeInputExternalIT.applyMigration(source, "V026__task_time_replay_checkpoint.sql");
        TimeInputExternalIT.applyMigration(source, "V043__task_time_source_segment_seal.sql");
      }
      var runtime = TimeExecutionExternalIT.runtime(source);
      var heads = mock(TimeExecutionMapper.class, delegatesTo(runtime.sessions().getMapper(TimeExecutionMapper.class)));
      var runs = mock(RunStartMapper.class, delegatesTo(runtime.runMapper()));
      var store = new MyBatisRunStartStore(runs, runtime.transactions(), Clock.systemUTC(), null,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          runtime.sessions().getMapper(TimeInputMapper.class), heads);
      var actor = TimeInputExternalIT.actor("dispatch-heads-" + UUID.randomUUID());
      var plan = continuous ? TimeContinuousSourceExternalIT.continuousPlan() : TimeExecutionExternalIT.plan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var registration = new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)), null,
          continuous ? new ContinuousPolicy(16, 64) : null);
      var lane = store.registerTimeInput(actor, row, registration).lanes().get(0).dependency();
      store.admitTimeInput(actor, row, TimeInputExternalIT.data(lane, 1, "first"));
      runtime.openFixture(actor, row);

      var issued = store.issueTimeFrame(actor, row);
      var work = issued.work();
      String stage = work.round().binding().stageId().value();
      assertEquals(Kind.DATA, work.round().kind());
      verify(heads, times(1)).stageHeads(row.operationId(), stage);
      verify(heads, never()).head(any(), any(), any());
      verify(heads, never()).checkpointMarks(any());

      var candidate = ExecutionFrame.of(work.round(), 1, List.of(), List.of(), work.inputProgress(), null, List.of());
      store.commitTimeFrame(actor, row, work, candidate, issued.permit());
      clearInvocations(heads);
      var recovered = store.issueTimeFrame(actor, row);
      assertNull(recovered.work());
      assertEquals(candidate.reference(), recovered.committed().frame());
      verify(heads, times(1)).stageHeads(row.operationId(), stage);

      clearInvocations(runs);
      assertTrue(store.confirmTimeFrame(actor, row, recovered.committed().binding(), candidate.reference())
          .recoveryConfirmed());
      verify(runs, times(1)).unitAssignment(any(), eq(work.round().binding().unitId().value()));
      verify(runs, never()).assignments(any());

      store.admitTimeInput(actor, row, InputProgressTest.input(lane, 2, Kind.WATERMARK, 60));
      clearInvocations(heads);
      var watermark = store.issueTimeFrame(actor, row);
      assertEquals(Kind.WATERMARK, watermark.work().round().kind());
      assertEquals(candidate.reference(), watermark.work().round().predecessor());
      verify(heads, times(1)).stageHeads(row.operationId(), stage);
      verify(heads, never()).head(any(), any(), any());
      verify(heads, never()).checkpointMarks(any());

      var pending = new Progress(null, watermark.work().safeTarget(), WatermarkStep.CALLBACK_PENDING, null, null, false);
      commitAndConfirm(store, actor, row, watermark, pending, List.of());
      clearInvocations(heads);
      var callback = store.issueTimeFrame(actor, row);
      assertEquals(Kind.WATERMARK_CALLBACK, callback.work().round().kind());
      assertEquals(watermark.work().round().input().deliveryId(), callback.work().round().control().causeId());
      verify(heads, times(1)).stageHeads(row.operationId(), stage);
      verify(heads, never()).head(any(), any(), any());
      verify(heads, never()).checkpointMarks(any());
    }
  }

  @Test @Timeout(120)
  void continuousDispatchStillBuildsARecoveryBaseAtTheFrameThreshold() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      for (String migration : List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V021__task_time_input_observation.sql",
          "V025__task_time_source_retention.sql", "V026__task_time_replay_checkpoint.sql",
          "V043__task_time_source_segment_seal.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var runtime = TimeExecutionExternalIT.runtime(database);
      var frames = mock(TimeExecutionMapper.class, delegatesTo(runtime.sessions().getMapper(TimeExecutionMapper.class)));
      var store = new MyBatisRunStartStore(runtime.runMapper(), runtime.transactions(), Clock.systemUTC(), null,
          SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
          runtime.sessions().getMapper(TimeInputMapper.class), frames);
      var actor = TimeInputExternalIT.actor("dispatch-checkpoint-" + UUID.randomUUID());
      var plan = TimeContinuousSourceExternalIT.continuousPlan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var registration = new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)), null,
          new ContinuousPolicy(16, 64));
      var lane = store.registerTimeInput(actor, row, registration).lanes().get(0).dependency();
      runtime.openFixture(actor, row);

      for (int position = 1; position <= 48; position++) {
        store.admitTimeInput(actor, row, TimeInputExternalIT.data(lane, position, "input-" + position));
        var issued = store.issueTimeFrame(actor, row);
        assertNull(issued.work().replayBase());
        commitAndConfirm(store, actor, row, issued, null, List.of());
      }

      store.admitTimeInput(actor, row, TimeInputExternalIT.data(lane, 49, "input-49"));
      clearInvocations(frames);
      var next = store.issueTimeFrame(actor, row);
      assertEquals(49, next.work().round().input().position().sourcePosition());
      assertEquals(48, next.work().replayBase().anchor().stateSeq());
      assertEquals(48, next.work().round().predecessor().stateSeq());
      verify(frames, times(1)).checkpointMarks(row.operationId());
      commitAndConfirm(store, actor, row, next, null, List.of());
      assertEquals(49, store.readTimeInput(actor, row).lanes().get(0).settled());
    }
  }

  @Test @Timeout(120)
  void admissionAfterDispatchKeepsTheIssuedFrameValidButCannotRewriteItsProgress() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var source = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(source);
      TimeInputExternalIT.applyMigration(source, "V018__task_time_execution.sql");
      TimeInputExternalIT.applyMigration(source, "V021__task_time_input_observation.sql");
      var runtime = TimeExecutionExternalIT.runtime(source);
      var store = runtime.store(false);
      var actor = TimeInputExternalIT.actor("admission-during-dispatch-" + UUID.randomUUID());
      var plan = TimeExecutionExternalIT.plan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var dependencies = new Revision("1");
      var lane = store.registerTimeInput(actor, row, new RegistrationRequest(dependencies,
          List.of(new Partition("p0", 1)))).lanes().get(0).dependency();
      var first = TimeInputExternalIT.data(lane, 1, "first");
      var second = TimeInputExternalIT.data(lane, 2, "second");
      store.admitTimeInput(actor, row, first);
      runtime.openFixture(actor, row);

      var issued = store.issueTimeFrame(actor, row);
      var work = issued.work();
      assertEquals(List.of(new LaneProgress(new Identity(lane.laneId()), dependencies, 1, 1)), work.inputProgress());
      store.admitTimeInput(actor, row, second);
      var candidate = ExecutionFrame.of(work.round(), 1, List.of(), List.of(), work.inputProgress(), null, List.of());
      var altered = ExecutionFrame.of(work.round(), 1, List.of(), List.of(),
          List.of(new LaneProgress(new Identity(lane.laneId()), dependencies, 2, 1)), null, List.of());

      assertEquals("TIME_EXECUTION_INPUT_SETTLEMENT_MISMATCH", assertThrows(RunStartException.class,
          () -> store.commitTimeFrame(actor, row, work, altered, issued.permit())).code());
      assertEquals(0, store.readTimeInput(actor, row).lanes().get(0).settled());
      assertEquals(candidate.reference(), store.commitTimeFrame(actor, row, work, candidate, issued.permit()).frame());
      store.confirmTimeFrame(actor, row, work.round().binding(), candidate.reference());
      var observed = store.readTimeInput(actor, row).lanes().get(0);
      assertEquals(2, observed.admitted());
      assertEquals(1, observed.settled());
      assertEquals(second.input(), store.issueTimeFrame(actor, row).work().round().input());
    }
  }

  @Test @Timeout(185)
  void onlyDurableLaneIsNeededToRecoverWorkAndLateCommitCannotUseTheCurrentOwner(@TempDir Path temporary) throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var source = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(source);
      TimeInputExternalIT.applyMigration(source, "V018__task_time_execution.sql");
      TimeInputExternalIT.applyMigration(source, "V019__task_time_capture.sql");
      var space = "time-dispatch-" + UUID.randomUUID();
      String admittedScope = admitAndHalt(config, space, temporary);
      var actor = TimeInputExternalIT.actor(space);
      var runtime = TimeExecutionExternalIT.runtime(source);
      var recovered = runtime.store(false);
      var row = recovered.find(actor, "start");
      assertEquals(admittedScope, row.runScope());
      var issued = runtime.store(false, 1_000).issueTimeFrame(actor, row);
      var work = issued.work();
      assertEquals(row.runScope(), work.round().binding().runScope().value());
      assertEquals(Kind.DATA, work.round().kind());
      assertEquals(1, work.round().input().position().sourcePosition());
      var codec = new AppendEventJsonCodec();
      var sourceRecord = codec.decode(work.round().input().eventPayload());
      var effectId = new Identity("first-effect");
      var output = codec.encode(new EventRecord(effectId, sourceRecord.value(), java.util.Map.of()));
      var effect = new Emission(effectId, new Identity("out"), OutputKind.DATA, null, output);
      var candidate = ExecutionFrame.of(work.round(), 1, List.of(), List.of(), work.inputProgress(), null, List.of(effect));
      while (runtime.runMapper().sampleCommitMillis() < issued.permit().deadlineMillis()) Thread.sleep(40);
      assertEquals("TIME_EXECUTION_COMMIT_PERMIT_EXPIRED", assertThrows(RunStartException.class, () ->
          recovered.commitTimeFrame(actor, row, work, candidate, issued.permit())).code());
      assertEquals("TIME_EXECUTION_FRAME_NOT_FOUND", assertThrows(RunStartException.class, () ->
          recovered.readTimeFrame(actor, row, work.round().binding(), work.round().triggerId().value())).code());
      var renewed = recovered.issueTimeFrame(actor, row);
      assertEquals(work, renewed.work());
      assertEquals(candidate.reference(), recovered.commitTimeFrame(actor, row, work, candidate, renewed.permit()).frame());
      assertEquals(candidate.reference(), recovered.issueTimeFrame(actor, row).committed().frame());
      var capture = new Confirmation(work.round().binding(), candidate.reference());
      assertEquals("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED", assertThrows(RunStartException.class, () ->
          recovered.captureTimeFrame(actor, row, capture)).code());
      var captures = runtime.sessions().getMapper(TimeExecutionMapper.class);
      assertEquals(0, captures.captureCount(row.operationId()));
      recovered.confirmTimeFrame(actor, row, work.round().binding(), candidate.reference());
      var captured = recovered.captureTimeFrame(actor, row, capture);
      assertEquals(1, captured.effects());
      assertEquals(captured, recovered.captureTimeFrame(actor, row, capture));
      assertEquals(1, captures.captureCount(row.operationId()));
      var watermark = recovered.issueTimeFrame(actor, row);
      assertEquals(Kind.WATERMARK, watermark.work().round().kind());
      var target = watermark.work().safeTarget();
      assertNotNull(target);
      var pending = new Progress(null, target, WatermarkStep.CALLBACK_PENDING, null, null, false);
      commitAndConfirm(recovered, actor, row, watermark, pending, List.of());
      var callback = recovered.issueTimeFrame(actor, row);
      assertEquals(Kind.WATERMARK_CALLBACK, callback.work().round().kind());
      commitAndConfirm(recovered, actor, row, callback,
          new Progress(null, target, WatermarkStep.TIMERS_PENDING, null, null, false), List.of());
      var publish = recovered.issueTimeFrame(actor, row);
      assertEquals(Kind.PUBLISH_WATERMARK, publish.work().round().kind());
      commitAndConfirm(recovered, actor, row, publish, new Progress(target, null, WatermarkStep.NONE, null, null, false),
          List.of(new Emission(new Identity("watermark-effect"), new Identity("out"), OutputKind.WATERMARK, target, null)));
      assertEquals(60_000L, recovered.readTimeInput(actor, row).binding().safeWatermarkMillis());
      assertNull(recovered.issueTimeFrame(actor, row).work());
      System.out.printf("TIME_DISPATCH_COLD_START scope=%s trigger=%s missedDeadline=%d%n",
          row.runScope(), work.round().triggerId(), issued.permit().deadlineMillis());
    }
  }

  private static void commitAndConfirm(MyBatisRunStartStore store, io.gewu.platform.control.domain.RunStart.Actor actor,
      io.gewu.platform.control.domain.RunStart.Row run, io.gewu.platform.control.domain.TimeExecution.Issued round,
      Progress progress, List<Emission> outputs) {
    var work = round.work();
    var previous = work.round().predecessor();
    var candidate = ExecutionFrame.of(work.round(), previous == null ? 1 : previous.stateSeq() + 1, List.of(),
        List.of(), work.inputProgress(), progress, outputs);
    store.commitTimeFrame(actor, run, work, candidate, round.permit());
    store.confirmTimeFrame(actor, run, work.round().binding(), candidate.reference());
  }

  @Test @Timeout(135)
  void boundedEndUsesDurableRangeAndDoesNotExposeTerminalBeforeConfirmation() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var source = io.gewu.platform.control.config.ControlPersistence
        .dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyInputMigration(source);
      TimeInputExternalIT.applyMigration(source, "V018__task_time_execution.sql");
      TimeInputExternalIT.applyMigration(source, "V020__task_time_analysis.sql");
      TimeInputExternalIT.applyMigration(source, "V021__task_time_input_observation.sql");
      var runtime = TimeExecutionExternalIT.runtime(source);
      var store = runtime.store(false);
      var actor = TimeInputExternalIT.actor("time-bounded-" + UUID.randomUUID());
      var plan = TimeExecutionExternalIT.plan(true);
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var row = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var registration = new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)), new AnalysisRange(0, 90_000));
      var lane = store.registerTimeInput(actor, row, registration).lanes().get(0).dependency();
      store.admitTimeInput(actor, row, TimeInputExternalIT.data(lane, 1, "first"));
      var end = InputProgressTest.input(lane, 2, Kind.INPUT_END, 0);
      store.admitTimeInput(actor, row, end);
      runtime.openFixture(actor, row);
      commitAndConfirm(store, actor, row, store.issueTimeFrame(actor, row), null, List.of());

      var endWork = store.issueTimeFrame(actor, row);
      var target = endWork.work().terminalBoundary();
      assertEquals(90_000L, target.instant().toEpochMilli());
      commitAndConfirm(store, actor, row, endWork,
          new Progress(null, target, WatermarkStep.TIMERS_PENDING, null, null, false), List.of());
      var issued = store.issueTimeFrame(actor, row);
      var work = issued.work();
      assertEquals(Kind.FINALIZE, work.round().kind());
      assertEquals(target, work.round().control().analysisEnd());
      var marker = new Emission(new Identity("terminal"), new Identity("out"), OutputKind.INPUT_END, null, null);
      var finalFrame = ExecutionFrame.of(work.round(), 3, List.of(), List.of(), work.inputProgress(),
          new Progress(null, null, WatermarkStep.NONE, target, target, true), List.of(marker));
      store.commitTimeFrame(actor, row, work, finalFrame, issued.permit());
      assertEquals("SETTLED", store.readTimeInputReceipt(actor, row, end.input().deliveryId().value()).state());
      assertEquals("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED", assertThrows(RunStartException.class, () ->
          store.confirmedTimeOutputs(actor, row, work.round().binding(), finalFrame.reference())).code());
      store.confirmTimeFrame(actor, row, work.round().binding(), finalFrame.reference());
      assertEquals(List.of(marker), store.confirmedTimeOutputs(actor, row, work.round().binding(), finalFrame.reference()));
      assertNull(store.issueTimeFrame(actor, row).work());
    }
  }

  private static String admitAndHalt(Path configuration, String space, Path temp) throws Exception {
    var output = temp.resolve("original-process.log");
    var java = Path.of(System.getProperty("java.home"), "bin", "java");
    var original = new ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8",
        "-Dwp17.local-database=" + Boolean.getBoolean("wp17.local-database"),
        "-Dtime.input.plan=" + System.getProperty("time.input.plan"), "-cp", System.getProperty("java.class.path"),
        TimeDispatchIntakeProcess.class.getName(), configuration.toString(), space)
        .redirectErrorStream(true).redirectOutput(output.toFile()).start();
    try {
      assertTrue(original.waitFor(65, TimeUnit.SECONDS));
      assertEquals(72, original.exitValue(), () -> read(output));
      return read(output).lines().filter(line -> line.startsWith("TIME_DISPATCH_ADMITTED "))
          .findFirst().orElseThrow().substring("TIME_DISPATCH_ADMITTED ".length());
    } finally {
      if (original.isAlive()) original.destroyForcibly();
    }
  }

  private static String read(Path path) {
    try {
      return Files.readString(path);
    } catch (java.io.IOException failure) {
      return failure.toString();
    }
  }
}
