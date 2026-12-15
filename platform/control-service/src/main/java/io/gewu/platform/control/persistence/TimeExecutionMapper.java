package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.TimeExecution.Head;
import io.gewu.platform.control.domain.TimeExecution.Material;
import io.gewu.platform.control.domain.TimeExecution.Capture;
import io.gewu.platform.control.domain.TimeExecution.CaptureKey;
import io.gewu.platform.control.domain.TimeExecution.CaptureRelease;
import io.gewu.platform.control.domain.TimeExecution.Checkpoint;
import io.gewu.platform.control.domain.TimeExecution.CheckpointMark;
import io.gewu.platform.control.domain.TimeExecution.Cut;
import io.gewu.platform.control.domain.TimeExecution.EffectProgress;
import io.gewu.platform.control.domain.TimeExecution.PositionCompletion;
import io.gewu.platform.control.domain.TimeRecovery.Branch;
import io.gewu.platform.control.domain.TimeRecovery.Decision;
import io.gewu.platform.control.domain.TimeRecovery.Retirement;
import io.gewu.platform.control.domain.TimeRecovery.State;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface TimeExecutionMapper {
  List<PositionCompletion> completedTimePositions(@Param("operation") String operation, @Param("channel") String channel,
      @Param("lane") String lane, @Param("after") long after, @Param("through") long through);
  boolean hasTimePositionCompletions(@Param("operation") String operation);
  List<PositionCompletion> timePositionCompletions(@Param("operation") String operation, @Param("limit") int limit);
  int retainTimePositionCompletion(PositionCompletion position);
  int releaseTimePositionCompletion(PositionCompletion position);
  Capture captureByEffect(@Param("operation") String operation, @Param("effect") String effect);
  Head head(@Param("operation") String operation, @Param("stage") String stage, @Param("unit") String unit);

  List<Head> stageHeads(@Param("operation") String operation, @Param("stage") String stage);
  List<Head> unitHeads(@Param("operation") String operation, @Param("stage") String stage,
      @Param("units") List<String> units);
  boolean hasHeadRequiringStageSelection(@Param("operation") String operation, @Param("stage") String stage,
      @Param("checkpointInterval") int checkpointInterval, @Param("checkpointBytes") long checkpointBytes);

  int insertHead(Head head);

  int advanceHead(@Param("before") Head before, @Param("after") Head after,
      @Param("deadlineMillis") long deadlineMillis);

  int confirm(@Param("head") Head head, @Param("sequence") long sequence, @Param("digest") String digest);
  int rebindHead(@Param("head") Head head, @Param("branch") String branch);
  List<Branch> branches(@Param("operation") String operation, @Param("stage") String stage, @Param("unit") String unit);
  List<Branch> branchesFrom(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit, @Param("baseSeq") long baseSeq, @Param("ownerEpoch") long ownerEpoch);
  boolean hasBranchesAfterCheckpoints(@Param("operation") String operation, @Param("bases") List<Checkpoint> bases);
  int deleteBranchesThrough(@Param("checkpoint") Checkpoint checkpoint);
  int insertBranch(Branch branch);
  Decision timeRecovery(@Param("operation") String operation, @Param("recovery") String recovery);
  Decision currentTimeRecovery(@Param("operation") String operation, @Param("expectedRevision") long expectedRevision);
  int insertTimeRecovery(Decision decision);
  int timeRecoveryState(@Param("decision") Decision decision, @Param("state") State state, @Param("failure") String failure);
  Retirement timeWorkerRetirement(@Param("operation") String operation, @Param("command") String command);
  boolean hasTimeWorkerRetirements(@Param("operation") String operation);
  int insertTimeWorkerRetirement(Retirement retirement);
  int releaseTimeWorkerRetirement(@Param("operation") String operation, @Param("command") String command,
      @Param("session") String session);

  Material byTrigger(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit, @Param("trigger") String trigger);

  List<Material> orderedFrames(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit);
  Material frameAt(@Param("head") Head head, @Param("sequence") long sequence);
  List<Material> framesAfter(@Param("head") Head head, @Param("baseSeq") long baseSeq, @Param("limit") int limit);
  boolean hasFramesAfterCheckpoints(@Param("operation") String operation, @Param("bases") List<Checkpoint> bases);
  int deleteFramesThrough(@Param("checkpoint") Checkpoint checkpoint);
  int pruneHead(@Param("head") Head head, @Param("bytes") long bytes);
  int clearCompletedProgress(@Param("head") Head head);
  boolean hasPendingControl(@Param("operation") String operation, @Param("deliveries") List<String> deliveries);
  int clearCompletedControls(@Param("operation") String operation, @Param("deliveries") List<String> deliveries);

  Checkpoint checkpoint(@Param("operation") String operation, @Param("stage") String stage, @Param("unit") String unit);
  List<Checkpoint> checkpointCandidates(@Param("operation") String operation, @Param("heads") List<Head> heads);
  List<Checkpoint> checkpoints(@Param("operation") String operation);
  boolean hasUnreclaimedCheckpoints(@Param("operation") String operation);
  List<Checkpoint> unreclaimedCheckpoints(@Param("operation") String operation, @Param("limit") int limit);
  List<CheckpointMark> checkpointMarks(@Param("operation") String operation);
  int saveCheckpoint(Checkpoint checkpoint);
  int markFramesReclaimed(Checkpoint checkpoint);
  Cut replayCut(@Param("operation") String operation);
  int saveReplayCut(Cut cut);

  EffectProgress effectProgress(@Param("operation") String operation);
  int initializeEffectProgress(@Param("operation") String operation);
  boolean hasExecutionHeads(@Param("operation") String operation);
  int incrementProduced(@Param("operation") String operation, @Param("count") int count);
  int incrementCaptured(@Param("operation") String operation, @Param("count") int count);
  int incrementReleased(@Param("operation") String operation, @Param("count") int count);
  CaptureRelease captureRelease(@Param("head") Head head);
  int saveCaptureRelease(Checkpoint checkpoint);

  List<Material> publications(@Param("operation") String operation, @Param("stage") String stage,
      @Param("cause") String cause);

  List<Material> dataEmissionFrames(@Param("operation") String operation, @Param("stage") String stage,
      @Param("after") Material after, @Param("limit") int limit);

  int insertFrame(Material material);

  List<Capture> captured(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit, @Param("sequence") long sequence);
  List<Capture> capturedBefore(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit, @Param("sequence") long sequence);
  List<Capture> capturedBetween(@Param("head") Head head, @Param("baseSeq") long baseSeq, @Param("before") long before);
  List<CaptureKey> capturedKeys(@Param("operation") String operation, @Param("stage") String stage,
      @Param("effects") List<String> effects);
  int deleteCapturesThrough(@Param("checkpoint") Checkpoint checkpoint);

  int captureCount(@Param("operation") String operation);
  List<Capture> runCaptures(@Param("operation") String operation, @Param("limit") int limit);

  int insertCapture(Capture capture);
}
