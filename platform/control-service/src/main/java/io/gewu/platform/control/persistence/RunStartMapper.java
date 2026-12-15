package io.gewu.platform.control.persistence;

import io.gewu.platform.control.application.RunAuditProjector.Event;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.control.domain.UnitMigration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface RunStartMapper {
  Boolean debugExpired(String request);
  boolean ownsDebugClosure(@Param("r") Row run);
  Row lockDispatch(@Param("t") io.gewu.platform.control.domain.StrictAsync.Ticket ticket);
  record TaskSlot(String graphId, String activeRunId) {}

  int ensureTask(@Param("a") Actor actor, @Param("c") Command command);
  TaskSlot lockTask(@Param("a") Actor actor, @Param("task") String taskId);
  int assignTask(@Param("r") Row row);
  int releaseTask(@Param("r") Row row);
  int replaceTimeWorker(@Param("prior") WorkerCommand prior, @Param("candidate") WorkerCommand candidate);
  StageReplica stageReplica(@Param("run") Row row, @Param("placement") String placement);
  StageReplica stageReplicaById(@Param("run") Row row, @Param("replica") String replicaId);
  Assignment unitAssignment(@Param("run") Row row, @Param("unit") String unitId);
  List<Assignment> unitAssignments(@Param("run") Row row, @Param("units") List<String> unitIds);
  List<StageReplica> openStageReplicas(@Param("run") Row row, @Param("limit") int limit);
  boolean stageReplicaExists(@Param("run") Row row, @Param("replica") String replicaId);
  int insertStageReplica(@Param("entry") StageReplica replica);
  int stageReplicaReady(@Param("entry") StageReplica replica);
  int stageReplicaDraining(@Param("entry") StageReplica replica);
  int stageReplicaClosed(@Param("entry") StageReplica replica);
  boolean stageReplicaOwnsUnits(@Param("entry") StageReplica replica);
  UnitMigration unitMigration(@Param("run") Row run, @Param("migration") String migrationId);
  boolean activeUnitMigration(@Param("run") Row run, @Param("unit") String unitId);
  boolean activeRunMigrations(@Param("run") Row run);
  boolean replicaMigrationTarget(@Param("replica") StageReplica replica);
  boolean replicaAcceptingMigration(@Param("replica") StageReplica replica);
  UnitMigration switchedUnitMigration(@Param("run") Row run, @Param("unit") String unitId, @Param("priorEpoch") long priorEpoch);
  int insertUnitMigration(@Param("entry") UnitMigration migration);
  int recordUnitMigrationCopy(@Param("entry") UnitMigration migration, @Param("evidence") String evidence);
  int freezeUnitMigration(@Param("entry") UnitMigration migration, @Param("evidence") String evidence, @Param("at") long at);
  int switchUnitMigration(@Param("entry") UnitMigration migration, @Param("at") long at);
  int cancelUnitMigration(@Param("entry") UnitMigration migration);
  int fenceUnitAssignment(@Param("owner") Assignment owner);
  Row find(@Param("a") Actor actor, @Param("request") String requestId);
  record ObservedRun(String operationId, String runId, String runScope, Phase phase, String runSpecFingerprint) {}
  record ObservedFrames(int settled, int captured) {}
  record ObservedDeliveries(int pending, int unknownCount, int acknowledged) {}

  ObservedRun observedOwnerRun(@Param("r") Row run);
  ObservedRun observedScopedRun(@Param("viewer") SampleObservation.Viewer viewer, @Param("operation") String operationId);
  Integer observedStaged(@Param("id") String operationId);
  Integer observedAdmitted(@Param("id") String operationId);
  int observedInbox(@Param("id") String operationId);
  ObservedFrames observedFrames(@Param("id") String operationId);
  Integer observedFrontier(@Param("id") String operationId);
  int observedEffects(@Param("id") String operationId);
  String observedTarget(@Param("r") ObservedRun run);
  Integer observedCutoff(@Param("id") String operationId);
  ObservedDeliveries observedDelivery(@Param("scope") String runScope, @Param("cutoff") Integer cutoff);

  default SampleObservation.Progress sampleObservation(Row run) {
    return readObservation(observedOwnerRun(run));
  }

  default SampleObservation.Progress scopedSampleObservation(SampleObservation.Viewer viewer, String operationId) {
    return readObservation(observedScopedRun(viewer, operationId));
  }

  /** 调用方在同一只读快照内读取。先核验归属，再按操作或运行范围读取各表。 */
  private SampleObservation.Progress readObservation(ObservedRun run) {
    if (run == null) return null;

    String id = run.operationId();
    var frames = observedFrames(id);
    String target = observedTarget(run);
    var deliveries = new ObservedDeliveries(0, 0, 0);
    if (target != null) {
      boolean terminated = run.phase() == Phase.STOPPED || run.phase() == Phase.COMPLETED;
      Integer cutoff = terminated ? observedCutoff(id) : null;
      if (!terminated || cutoff != null) {
        deliveries = observedDelivery(run.runScope(), cutoff);
      }
    }

    return new SampleObservation.Progress(run.runId(), run.runScope(), run.phase(), run.runSpecFingerprint(),
        observedStaged(id), observedAdmitted(id), observedInbox(id), frames.settled(), observedFrontier(id),
        frames.captured(), observedEffects(id), target, deliveries.pending(), deliveries.unknownCount(), deliveries.acknowledged(),
        SampleObservation.AttemptTelemetry.NOT_COLLECTED);
  }
  Row lock(@Param("a") Actor actor, @Param("request") String requestId);
  Row lockSampleResult(@Param("reader") SampleResultPolicy.Reader reader,@Param("id") String id,
      @Param("byOperation") boolean byOperation);
  Row originalRun(@Param("r") Row next,@Param("id") String operationId);
  String stoppedRun(@Param("a") Actor actor,@Param("task") String taskId);
  int insert(@Param("r") Row row);
  int fix(@Param("r") Row row, @Param("spec") Spec spec);
  int phase(@Param("r") Row row, @Param("next") Phase phase, @Param("reason") String reason);
  int insertReference(@Param("r") Row row, @Param("ref") Reference reference);
  List<Reference> references(@Param("r") Row row);
  int referenceState(@Param("r") Row row, @Param("ref") Reference reference, @Param("next") ReferenceState next);
  WorkerCommand workerBase(@Param("r") Row row);

  /** 恢复接管进度优先于原计划续跑进度，且必须属于当前命令。 */
  default WorkerCommand worker(Row row) {
    var command = workerBase(row);
    if (command == null) return null;
    var recovery = activeSampleRecovery(row, command.commandId());
    var resume = recovery == null ? sampleResume(row) : null;
    if (recovery == null && resume == null) return command;
    return new WorkerCommand(command.operationId(), command.commandId(), command.workerId(), command.sessionId(),
        command.sdkDigest(), command.commandDigest(), command.state(),
        recovery == null ? resume.confirmedPosition() : recovery.protectedPosition(),
        recovery == null ? resume.confirmedPrefix() : recovery.protectedPrefix());
  }
  int insertWorker(@Param("command") WorkerCommand command);
  int workerState(@Param("command") WorkerCommand command, @Param("next") String state);
  Gate gate(@Param("r") Row row);
  List<Assignment> assignments(@Param("r") Row row);
  int insertGate(@Param("gate") Gate gate);
  int insertAssignment(@Param("unit") Assignment assignment);
  int closeGate(@Param("gate") Gate gate);
  int revokeAssignments(@Param("r") Row row);
  SampleInput.Source sampleSource(@Param("r") Row row);
  List<SampleInput.StoredRecord> sampleRecords(@Param("r") Row row);
  int insertSampleSource(@Param("source") SampleInput.Source source);
  int insertSampleRecords(@Param("source") SampleInput.Source source,@Param("records") List<SampleInput.StoredRecord> records);
  SampleInput.StoredRecord sampleRecord(@Param("r") Row row,@Param("position") int position);
  SampleIngress.Source ingressSource(@Param("r") Row row);
  List<SampleIngress.Lane> ingressLanes(@Param("r") Row row);
  List<SampleIngress.Inbox> unitInboxes(@Param("r") Row row);
  SampleIngress.Inbox unitInbox(@Param("r") Row row,@Param("unit") String unitId);
  List<SampleIngress.Delivery> inboxDeliveries(@Param("r") Row row,@Param("position") int position);
  int inboxDeliveryCount(@Param("r") Row row);
  int insertIngressSource(@Param("source") SampleIngress.Source source);
  int insertIngressLane(@Param("lane") SampleIngress.Lane lane);
  int insertUnitInbox(@Param("inbox") SampleIngress.Inbox inbox);
  int insertInboxDelivery(@Param("delivery") SampleIngress.Delivery delivery);
  int advanceIngressSource(@Param("source") SampleIngress.Source prior,@Param("position") int position);
  int advanceIngressLane(@Param("lane") SampleIngress.Lane prior,@Param("next") long sequence);
  int advanceUnitInbox(@Param("inbox") SampleIngress.Inbox prior,@Param("next") long sequence);
  int openSampleGate(@Param("gate") Gate gate);
  int insertSampleExecution(@Param("binding") SampleExecution.Binding binding);
  SampleExecution.Binding sampleExecution(@Param("r") Row run);
  SampleExecution.Frame sampleFrame(@Param("r") Row run,@Param("position") int position);
  int insertSampleFrame(@Param("frame") SampleExecution.Frame frame);
  long sampleCommitMillis();
  int commitSampleFrame(@Param("frame") SampleExecution.Frame frame,@Param("prefix") String prefix,
      @Param("result") String result,@Param("deadlineMillis") long deadlineMillis);
  int advanceSampleFrame(@Param("frame") SampleExecution.Frame frame,@Param("next") String next);
  int insertCaptureEffect(@Param("effect") SampleExecution.Effect effect);
  List<SampleExecution.Effect> captureEffects(@Param("r") Row run,@Param("position") int position);
  int capturedEffectCount(@Param("r") Row run);
  int capturedSampleCount(@Param("r") Row run);
  SampleTermination.Decision sampleTermination(@Param("r") Row run);
  int insertSampleTermination(@Param("decision") SampleTermination.Decision decision);
  int drainSampleGate(@Param("gate") Gate gate);
  List<SampleIngress.KeyRoute> sampleKeyRoutes(@Param("r") Row run);
  int insertSampleKeyRoute(@Param("route") SampleIngress.KeyRoute route);
  SampleExecution.StateHead sampleStateHead(@Param("r") Row run,@Param("unit") String unitId);
  int insertSampleStateHead(@Param("head") SampleExecution.StateHead head);
  int advanceSampleStateHead(@Param("head") SampleExecution.StateHead head,@Param("position") int sourcePosition,
      @Param("sequence") long unitSequence);
  SampleRecovery.Decision sampleRecovery(@Param("r") Row run,@Param("id") String recoveryId);
  SampleRecovery.Decision activeSampleRecovery(@Param("r") Row run,@Param("command") String commandId);
  SampleRecovery.Decision fencedSampleRecovery(@Param("r") Row run,@Param("revision") long expectedRevision);
  int recoverySessionUsed(@Param("r") Row run,@Param("revision") long fromRevision,@Param("session") String sessionId);
  int supersedeSampleRecovery(@Param("decision") SampleRecovery.Decision decision);
  int insertSampleRecovery(@Param("decision") SampleRecovery.Decision decision);
  int fenceSampleGate(@Param("gate") Gate gate);
  int activateRecoveredGate(@Param("gate") Gate gate,@Param("candidate") WorkerCommand candidate,@Param("layout") String layout,
      @Param("mode") String mode);
  int activateSampleRecovery(@Param("decision") SampleRecovery.Decision decision);
  int replaceWorker(@Param("prior") WorkerCommand prior,@Param("candidate") WorkerCommand candidate);
  int rearmAssignment(@Param("prior") Assignment prior,@Param("next") Assignment next);
  int rebindSampleSource(@Param("source") SampleIngress.Source source,@Param("layout") String layout);
  List<SampleExecution.Frame> sampleFrames(@Param("r") Row run);
  List<SampleExecution.Frame> archivableSampleTail(@Param("decision") SampleRecovery.Decision decision,
      @Param("after") int after, @Param("limit") int limit);
  int insertArchivedFrames(@Param("archive") String archive, @Param("rows") List<SampleExecution.Frame> rows);

  /** 原运行锁由恢复事务持有。分批保存尾帧后，调用方核对数量，再在同一事务移除原帧。 */
  default int archiveSampleTail(SampleRecovery.Decision decision) {
    int after = decision.protectedPosition();
    int count = 0;
    int batchSize = 8;
    while (true) {
      var frames = archivableSampleTail(decision, after, batchSize);
      if (frames.isEmpty()) return count;
      count += insertArchivedFrames(decision.recoveryId(), frames);
      if (frames.size() < batchSize) return count;
      after = frames.get(frames.size() - 1).sourcePosition();
    }
  }
  int removeSampleTail(@Param("decision") SampleRecovery.Decision decision);
  List<String> activeRecoveryArchives(@Param("id") String operationId, @Param("before") Long beforeRevision);
  SampleExecution.Frame firstDiscardedSampleFrame(@Param("id") String operationId,
      @Param("archives") List<String> archives, @Param("position") int position);

  /** 按原接管代次从新到旧查找，批量读取，避免按每个接管归档逐条查询。 */
  default SampleExecution.Frame discardedSampleFrame(Row run, int position) {
    var ordered = List.copyOf(new LinkedHashSet<>(activeRecoveryArchives(run.operationId(), null)));
    for (int offset = 0; offset < ordered.size(); offset += 64) {
      var batch = ordered.subList(offset, Math.min(offset + 64, ordered.size()));
      var frame = firstDiscardedSampleFrame(run.operationId(), batch, position);
      if (frame != null) return frame;
    }
    return null;
  }
  int archivedRecoveryPositions(@Param("decision") SampleRecovery.Decision decision,@Param("archive") String archiveId,
      @Param("through") int throughPosition);
  List<Integer> archivedPositionsIn(@Param("decision") SampleRecovery.Decision decision,
      @Param("archives") List<String> archives, @Param("issued") int issued);

  default int archivedPausePositions(SampleRecovery.Decision decision, String archiveId, int issued) {
    var ids = new LinkedHashSet<String>();
    ids.add(archiveId);
    ids.addAll(activeRecoveryArchives(decision.operationId(), decision.expectedGateRevision()));
    var archives = new ArrayList<>(ids);
    var positions = new BitSet();
    for (int offset = 0; offset < archives.size(); offset += 64) {
      var batch = archives.subList(offset, Math.min(offset + 64, archives.size()));
      archivedPositionsIn(decision, batch, issued).forEach(positions::set);
    }
    return positions.cardinality();
  }
  int resetSampleStateHeads(@Param("r") Row run);
  List<SampleExecution.StateHead> sampleStateHeads(@Param("r") Row run);
  SampleExecution.ConfirmedFrontier confirmedSampleFrontier(@Param("r") Row run);
  int insertConfirmedFrontier(@Param("frontier") SampleExecution.ConfirmedFrontier frontier);
  int advanceConfirmedFrontier(@Param("prior") SampleExecution.ConfirmedFrontier prior,
      @Param("next") SampleExecution.ConfirmedFrontier next);
  SamplePause.Decision samplePause(@Param("r") Row run,@Param("id") String pauseId);
  SamplePause.Decision activeSamplePause(@Param("r") Row run);
  int insertSamplePause(@Param("decision") SamplePause.Decision decision);
  int samplePausePhase(@Param("r") Row run,@Param("decision") SamplePause.Decision decision,
      @Param("next") SamplePause.Phase phase,@Param("position") int position,@Param("prefix") String prefix);
  int changeSamplePauseGate(@Param("gate") Gate gate,@Param("next") String mode);
  SampleCheckpoint.Record sampleCheckpoint(@Param("r") Row run);
  int insertSampleCheckpoint(@Param("c") SampleCheckpoint.Record record);
  int changeSampleCheckpointPhase(@Param("c") SampleCheckpoint.Record record,@Param("next") SampleCheckpoint.Phase phase);
  List<SampleCheckpoint.Reference> checkpointReferences(@Param("r") Row run);
  int insertCheckpointReference(@Param("ref") SampleCheckpoint.Reference reference);
  int changeCheckpointReference(@Param("ref") SampleCheckpoint.Reference prior,@Param("source") String sourceOperationId,
      @Param("next") SampleCheckpoint.State state);
  SampleResume.Claim sampleResume(@Param("r") Row run);
  SampleResume.Claim activeSampleResume(@Param("r") Row source);
  int insertSampleResume(@Param("c") SampleResume.Claim claim);
  int changeSampleResume(@Param("c") SampleResume.Claim claim,@Param("next") SampleResume.State next);
  int inheritSampleFrames(@Param("r") Row next,@Param("c") SampleResume.Claim claim);
  SampleDelivery.Binding sampleDeliveryBinding(@Param("r") Row run);
  int insertSampleDeliveryBinding(@Param("b") SampleDelivery.Binding binding);
  int insertSampleDelivery(@Param("e") SampleDelivery.Effect effect);
  SampleDelivery.Effect sampleDelivery(@Param("r") Row run,@Param("id") String effectId);
  SampleDelivery.Effect lockSampleDelivery(@Param("r") Row run,@Param("id") String effectId);
  int samplePendingDeliveryCount(@Param("r") Row run,@Param("cutoff") Integer cutoff);
  String firstPendingDelivery(@Param("r") Row run,@Param("cutoff") Integer cutoff);
  String lockFirstPendingDelivery(@Param("r") Row run,@Param("cutoff") Integer cutoff);
  String sampleDeliveryPayload(@Param("e") SampleDelivery.Effect effect);
  int reserveSampleDelivery(@Param("e") SampleDelivery.Effect effect,@Param("attempt") String attemptId);
  int acknowledgeSampleDelivery(@Param("e") SampleDelivery.Effect effect,@Param("receipt") String receiptId);
  int audit(@Param("id") String eventId, @Param("r") Row row, @Param("event") String event);
  int auditSampleResult(@Param("id") String eventId,@Param("r") Row row,@Param("reader") SampleResultPolicy.Reader reader,
      @Param("event") String event);
  List<Event> pendingRunAudit(@Param("limit") int limit,@Param("spaceId") String spaceId);
  int confirmRunAuditProjection(@Param("id") String eventId,@Param("spaceId") String spaceId);
  int deferRunAuditProjection(@Param("id") String eventId,@Param("micros") long retryMicros,@Param("spaceId") String spaceId);
}
