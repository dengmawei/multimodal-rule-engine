package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.StrictAsyncWork.*;
import java.util.List;

public interface RunStartStore {
  InitialRunAuthority.Snapshot activateStrict(Actor a, Row r);
  void bindDebugStrict(Actor a,Row r,io.gewu.platform.plan.DebugFixture fixture);
  long advanceDebugClock(Actor a,Row r,String stepId);
  StrictAsync.View releaseDebugMock(Actor a,Row r,String stepId);
  void cancelDebugStrict(Actor a,Row r);
  StrictAsync.View admitStrict(Actor a, Row r, StrictAsync.Input input);
  StrictAsync.View markStrict(Actor a,Row r,StrictAsync.Marker marker);
  StrictAsync.View readStrict(Actor a, Row r, String delivery);
  StrictAsync.PendingPage pendingStrict(Actor a,Row r);
  StrictAsync.Results strictResults(SampleResultPolicy.Reader reader, String request, String delivery,SampleResultPolicy policy);
  List<TimeExecution.Confirmation> pendingDebugCaptures(Actor actor,Row run);
  StrictAsync.Captures debugStrictResults(SampleResultPolicy.Reader reader, String request, int limit, SampleResultPolicy policy);
  StrictAsync.Step nextStrict(Actor a, Row r, String delivery);
  StrictAsync.View commitStrictStart(Actor a, Row r, Start work, StartFrame frame);
  StrictAsync.View receiveStrict(Actor a, Row r, Attempt work, Outcome outcome);
  StrictAsync.View commitStrictEnd(Actor a, Row r, Complete work, EndFrame frame);
  StrictAsync.View commitStrictTimer(Actor a, Row r, String delivery, TimerWork work, TimerFrame frame);
  StrictAsync.Lease claimStrict(String serviceActor);
  StrictAsync.Step nextStrict(StrictAsync.Lease lease,boolean attemptCapacity);
  void recordStrict(StrictAsync.Lease lease,StrictAsync.Step step,StrictAsync.Candidate candidate);
  void deferStrict(StrictAsync.Lease lease);
  Row accept(Actor actor, Command command);
  Row acceptFresh(Actor actor,Command command);
  Row acceptResume(Actor actor,String sourceRequestId,SampleResume.Request request);
  SampleResume.PackageOrigin resumePackage(Actor actor,Row row,Reference reference);
  Row find(Actor actor, String requestId);
  SampleObservation.Progress readSampleObservation(Actor actor, String requestId);
  SampleObservation.Progress readScopedSampleObservation(SampleObservation.Viewer viewer,String operationId);
  Row fix(Actor actor, Row original, Spec spec);
  List<Reference> references(Actor actor, Row original);
  Row recordAcquired(Actor actor, Row original, Reference reference);
  Row markPrepared(Actor actor, Row original);
  WorkerCommand reserveWorker(Actor actor, Row original, WorkerPreparation.IdentityProof target);
  WorkerCommand worker(Actor actor, Row original);
  WorkerCommand recordWorkerReady(Actor actor, Row original, WorkerPreparation.Receipt receipt);
  WorkerCommand recordWorkerClosed(Actor actor, Row original, WorkerPreparation.Receipt receipt);
  StageReplica readStageReplica(Actor actor, Row original, String placementId);
  List<StageReplica> openStageReplicas(Actor actor, Row original, int limit);
  StageReplica stageReplicaForUnit(Actor actor, Row original, InitialRunAuthority.Assignment owner);
  UnitMigration beginUnitMigration(Actor actor, Row original, String migrationId, UnitMigration.Request request);
  UnitMigration readUnitMigration(Actor actor, Row original, String migrationId);
  StageReplica unitMigrationTarget(Actor actor, Row original, String migrationId);
  UnitMigration.Step nextUnitMigrationCopy(Actor actor, Row original, String migrationId);
  UnitMigration recordUnitMigrationCopy(Actor actor, Row original, String migrationId,
      io.gewu.platform.plan.TimeUnitPreparation.Copy copy, io.gewu.platform.plan.TimeUnitPreparation.Ready proof);
  UnitMigration recordStrictUnitMigrationReady(Actor actor, Row original, String migrationId,
      UnitMigration.StrictBasis basis, InitialUnitPreparation.Ready ready);
  UnitMigration freezeUnitMigration(Actor actor, Row original, String migrationId);
  UnitMigration switchUnitMigration(Actor actor, Row original, String migrationId);
  UnitMigration cancelUnitMigration(Actor actor, Row original, String migrationId);
  StageReplica reserveStageReplica(Actor actor, Row original, String placementId, Identity stageId,
      WorkerPreparation.IdentityProof worker);
  StageReplica recordStageReplicaReady(Actor actor, Row original, String placementId, InitialUnitPreparation.Ready proof);
  StageReplica markStageReplicaDraining(Actor actor, Row original, String placementId);
  StageReplica beginStageReplicaDrain(Actor actor, Row original, String placementId);
  StageReplica recordStageReplicaClosed(Actor actor, Row original, String placementId, WorkerPreparation.Receipt proof);
  InitialRunAuthority.Snapshot armInitialUnits(Actor actor, Row original, InitialUnitPreparation.Ready readiness);
  InitialRunAuthority.Snapshot readInitialAuthority(Actor actor, Row original);
  SampleInput.Receipt stageSample(Actor actor, Row original, SampleInput.Candidate candidate);
  SampleInput.Receipt readSample(Actor actor, Row original);
  SampleIngress.Ready registerSampleIngress(Actor actor,Row original);
  SampleIngress.Ready readSampleIngress(Actor actor,Row original);
  SampleIngress.Receipt admitSample(Actor actor,Row original,int sourcePosition);
  SampleIngress.Receipt readSampleAdmission(Actor actor,Row original,int sourcePosition);
  InputProgress.View registerTimeInput(Actor actor, Row original, InputProgress.RegistrationRequest request);
  InputProgress.View readTimeInput(Actor actor, Row original);
  InputProgress.Receipt admitTimeInput(Actor actor, Row original, InputProgress.Request request);
  List<KafkaIngress.Cursor> registerKafkaIngress(Actor actor, Row run, KafkaIngress.Registration registration);
  List<KafkaIngress.Cursor> readKafkaIngress(Actor actor, Row run);
  InitialRunAuthority.Gate readKafkaRunGate(Actor actor, Row run);
  KafkaIngress.Accepted acceptKafkaIngress(Actor actor, Row run, KafkaIngress.Partition partition,
      long expectedNextOffset, long offset, Integer leaderEpoch, KafkaIngress.Body body);
  KafkaIngress.AcceptedBatch acceptKafkaBatch(Actor actor, Row run, KafkaIngress.Partition partition,
      long expectedNextOffset, List<KafkaIngress.PolledRecord> records);
  List<TimeExecution.Confirmation> pendingKafkaCaptures(Actor actor, Row run);
  TimeDelivery.Reservation claimKafkaDelivery(Actor actor, Row run, SampleDelivery.Target expectedTarget);
  boolean compactKafkaInputUnderPressure(Actor actor, Row run);
  long pruneKafkaReplayFrames(Actor actor, Row run);
  boolean releaseKafkaDeliveredCaptures(Actor actor, Row run);
  InputProgress.Receipt readTimeInputReceipt(Actor actor, Row original, String deliveryId);
  InputProgress.SegmentPage timeSegments(Actor actor, Row original, String laneId, long afterSegment, int limit);
  InputProgress.ReplayPage replayTimeSegment(Actor actor, Row original, String laneId, long segment, long afterPosition, int limit);
  TimeExecution.Retention timeRetention(Actor actor, Row original);
  TimeExecution.Compaction compactTimeRetention(Actor actor, Row original, TimeExecution.CompactRequest request);
  TimeExecution.Retention releaseTimeCaptures(Actor actor, Row original);
  InitialRunAuthority.Snapshot activateTime(Actor actor, Row original, InitialUnitPreparation.Ready workerReady);
  TimeExecution.Issued issueTimeFrame(Actor actor, Row original);
  List<TimeExecution.Issued> issueKafkaTimeBatch(Actor actor, Row original, int limit);
  InitialRunAuthority.DispatchRoute readTimeDispatchRoute(Actor actor, Row original, ExecutionRound.Binding binding);
  InitialRunAuthority.DispatchRoute readTimeBatchRoute(Actor actor, Row original, List<ExecutionRound.Binding> bindings);
  TimeExecution.Receipt commitTimeFrame(Actor actor, Row original, TimeExecutionWork work, ExecutionFrame candidate,
      TimeExecution.CommitPermit permit);
  void commitKafkaStateBatch(Actor actor, Row original, List<TimeExecution.Issued> issued, TimeDataBatch.Result candidates);
  void confirmKafkaStateBatch(Actor actor, Row original, TimeDataBatch.Result candidates);
  TimeExecution.Receipt readTimeFrame(Actor actor, Row original, ExecutionRound.Binding binding, String trigger);
  TimeExecution.Receipt confirmTimeFrame(Actor actor, Row original, ExecutionRound.Binding binding, ExecutionRound.FrameRef frame);
  TimeExecution.CaptureReceipt captureTimeFrame(Actor actor, Row original, TimeExecution.Confirmation request);
  TimeExecution.CaptureReceipt captureKafkaTimeFrame(Actor actor, Row original, TimeExecution.Confirmation request);
  Row freezeTimeCompletion(Actor actor, Row original);
  Row finishTimeCompletion(Actor actor, Row original);
  Row holdTimeCompletion(Actor actor, Row original);
  WorkerCommand timeClosingWorker(Actor actor, Row original, Long stopGateRevision);
  boolean timeWorkerRetired(Actor actor, Row original, WorkerCommand expected);
  boolean hasTimeWorkerRetirements(Actor actor, Row original);
  void invalidateTimeWorker(Actor actor, Row original, WorkerCommand expected, WorkerPreparation.IdentityProof target);
  TimeExecution.Results readTimeResults(SampleResultPolicy.Reader reader, String requestId, int limit,
      SampleResultPolicy policy);
  TimeDelivery.Summary readTimeDeliverySummary(SampleResultPolicy.Reader reader, String ref, boolean byOperation);
  TimeDelivery.Progress readTimeDelivery(SampleResultPolicy.Reader reader, String ref, boolean byOperation, String effectId);
  TimeDelivery.Work authorizeTimeDelivery(Actor actor, Row run, String effectId);
  TimeDelivery.Reservation reserveTimeDelivery(Actor actor, Row run, TimeDelivery.Work original);
  TimeDelivery.Progress observeTimeDelivery(Actor actor, Row run, TimeDelivery.Work original,
      SampleDelivery.Receipt receipt, boolean protect);
  TimeExecution.Results readScopedTimeResults(SampleResultPolicy.Reader reader, String operationId, int limit,
      SampleResultPolicy policy);
  TimeExecution.Recovery recoverTimeUnit(Actor actor, Row original, ExecutionRound.Binding binding);
  TimeRecovery.Reply beginTimeRecovery(Actor actor, Row run, TimeRecovery.Request request, WorkerPreparation.IdentityProof target);
  TimeRecovery.Reply readTimeRecovery(Actor actor, Row run, String recoveryId);
  TimeRecovery.Preparation prepareTimeRecovery(Actor actor, Row run, String recoveryId);
  TimeRecovery.Reply activateTimeRecovery(Actor actor, Row run, String recoveryId, WorkerPreparation.Receipt receipt,
      InitialUnitPreparation.Ready ready, List<ExecutionFrame> rehearsed);
  InitialRunAuthority.Snapshot changeTimePause(Actor actor, Row run, long expectedGateRevision,
      String runSpecFingerprint, boolean pause);
  Row beginTimeStop(Actor actor, Row run, long expectedGateRevision, String runSpecFingerprint);
  Row finishTimeStop(Actor actor, Row run, long stopGateRevision);
  List<ExecutionFrame.Emission> confirmedTimeOutputs(
      Actor actor, Row original, ExecutionRound.Binding binding, ExecutionRound.FrameRef frame);
  void requireSampleSettled(Actor actor,Row original);
  InitialRunAuthority.Snapshot activateSample(Actor actor,Row run,InitialUnitPreparation.Ready workerReady);
  SampleExecution.IssuedFrame issueSampleFrame(Actor actor,Row run,int position);
  SampleExecution.Progress commitSampleFrame(Actor actor,Row run,SampleRound.Work work,SampleRound.Result result,
      SampleExecution.CommitPermit permit);
  SampleExecution.Progress confirmSampleFrame(Actor actor,Row run,int position,String expectedWorkDigest);
  SampleExecution.Progress readSampleFrame(Actor actor,Row run,int position);
  SampleExecution.Captured captureSample(Actor actor,Row run,int position);
  SampleExecution.Captured readSampleCapture(SampleResultPolicy.Reader reader,String requestId,int position,
      SampleResultPolicy policy);
  SampleDelivery.Summary sampleDeliverySummary(Actor actor,Row run);
  SampleDelivery.Progress readSampleDelivery(Actor actor,Row run,String effectId);
  SampleDelivery.Work authorizeSampleDelivery(Actor actor,Row run,String effectId,SampleDelivery.Mode mode);
  SampleDelivery.Work reserveSampleDelivery(Actor actor,Row run,SampleDelivery.Work original,SampleDelivery.Mode mode);
  SampleDelivery.Progress acknowledgeSampleDelivery(Actor actor,Row run,SampleDelivery.Work original,SampleDelivery.Receipt receipt);
  SampleTermination.Progress beginSampleTermination(Actor actor,Row run,SampleTermination.Reason reason);
  SampleTermination.Progress readSampleTermination(Actor actor,Row run);
  Row freezeSampleTermination(Actor actor,Row run);
  Row finishSampleTermination(Actor actor,Row run);
  SampleCheckpoint.Progress readSampleCheckpoint(Actor actor,Row run);
  SampleCheckpoint.Progress beginDiscardSampleCheckpoint(Actor actor,Row run);
  SampleCheckpoint.Progress recordSampleCheckpointReference(Actor actor,Row run,String referenceId,SampleCheckpoint.PackageProof proof);
  SampleTermination.Report readSampleReport(SampleResultPolicy.Reader reader,String id,boolean byOperation,int effectLimit,
      SampleResultPolicy policy);
  SampleTermination.Check checkSampleResult(SampleResultPolicy.Reader reader,String requestId,int effectLimit,
      int sourcePosition,int outputPosition,String field,String expected);
  SampleRecovery.Decision readSampleRecovery(Actor actor,Row run,String recoveryId);
  SampleRecovery.Decision beginSampleRecovery(Actor actor,Row run,String recoveryId,long expectedRevision,
      WorkerPreparation.IdentityProof target);
  SampleRecovery.Decision activateSampleRecovery(Actor actor,Row run,String recoveryId,WorkerPreparation.Receipt receipt,
      InitialUnitPreparation.Ready ready);
  SamplePause.Progress beginSamplePause(Actor actor,Row run,String pauseId,long expectedRevision);
  SamplePause.Progress readSamplePause(Actor actor,Row run,String pauseId);
  SamplePause.Progress settleSamplePause(Actor actor,Row run,String pauseId);
  SamplePause.Progress resumeSamplePause(Actor actor,Row run,String pauseId,WorkerPreparation.Receipt receipt,
      InitialUnitPreparation.Ready ready);
  Row beginAbort(Actor actor, Row original, String reason);
  Row recordClosed(Actor actor, Row original, Reference reference);
  Row finishAbort(Actor actor, Row original);
}
