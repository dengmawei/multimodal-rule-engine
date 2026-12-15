package io.gewu.platform.worker.host;

import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.worker.application.PreparationLedger.PreparedTimeExecution;
import java.util.HashMap;
import java.util.Map;

/** 固定准备命令只服务本 Worker 会话。每轮从控制面给出的已提交前缀恢复工作集。 */
final class PreparedTimeRun implements PreparedTimeExecution {
  private static final PublicValueJsonCodec VALUES = new PublicValueJsonCodec();
  private static final int MAX_PRIMED_UNITS = 16;
  private final Command command;
  private final Map<String, TimeOperatorRunner> stages;
  private final AutoCloseable resources;
  private final Map<Identity, Installed> installed = new HashMap<>();

  private record Installed(Binding owner, String businessKey, Long assignmentRevision, TimeUnitPreparation.Ready ready,
      TimeOperatorRunner.Snapshot snapshot) {}

  PreparedTimeRun(Command command, Map<String, TimeOperatorRunner> stages, AutoCloseable resources) {
    this.command = command;
    this.stages = Map.copyOf(stages);
    this.resources = resources;
  }

  @Override
  public synchronized TimeUnitPreparation.Ready install(TimeUnitPreparation.Dispatch dispatch,
      InitialUnitPreparation.Layout layout) {
    var copy = dispatch.copy();
    var source = copy.source();
    var runner = stages.get(source.stageId().value());
    if (runner == null || command.selectedStageId() != null && !source.stageId().value().equals(command.selectedStageId())
        || !matchesRun(source) || !layout.digest().equals(dispatch.layoutDigest())) {
      throw new IllegalStateException("WORKER_TIME_COPY_TARGET_MISMATCH");
    }

    var prior = installed.get(source.unitId());
    var digest = copy.digest();
    if (prior != null && digest.equals(prior.ready().copyDigest())) return prior.ready();
    TimeOperatorRunner.Snapshot snapshot;
    if (copy.after() == null) {
      if (prior == null && installed.size() >= MAX_PRIMED_UNITS) {
        throw new IllegalStateException("WORKER_TIME_COPY_CAPACITY");
      }
      if (prior != null && (prior.ready().migrationId().equals(copy.migrationId()) || !newerCopy(copy, prior))) {
        throw new IllegalStateException("WORKER_TIME_COPY_FRONTIER_CHANGED");
      }
      snapshot = runner.restore(copy.replayBase(), copy.frames());
    } else {
      if (prior == null || !prior.ready().migrationId().equals(copy.migrationId())
          || !prior.owner().equals(source) || !prior.businessKey().equals(copy.businessKey())
          || prior.assignmentRevision() != null && !prior.assignmentRevision().equals(copy.assignmentRevision())
          || !prior.ready().through().equals(copy.after())) {
        throw new IllegalStateException("WORKER_TIME_COPY_FRONTIER_CHANGED");
      }
      snapshot = runner.extend(prior.snapshot(), copy.frames());
    }
    if (!copy.through().equals(snapshot.head())) throw new IllegalStateException("WORKER_TIME_COPY_FRONTIER_CHANGED");

    // 持有值、定时器与业务进度的已确认视图。安装过程中从不调用算子或派发复制得到的效果。
    var ready = new TimeUnitPreparation.Ready(command.commandId(), command.sessionId(), copy.migrationId(),
        snapshot.head(), digest);
    installed.put(source.unitId(), new Installed(source, copy.businessKey(), copy.assignmentRevision(), ready, snapshot));
    return ready;
  }

  private static boolean newerCopy(TimeUnitPreparation.Copy candidate, Installed prior) {
    long nextEpoch = candidate.source().ownerEpoch();
    long priorEpoch = prior.owner().ownerEpoch();
    return nextEpoch > priorEpoch || nextEpoch == priorEpoch && candidate.assignmentRevision() != null
        && (prior.assignmentRevision() == null || candidate.assignmentRevision() > prior.assignmentRevision());
  }

  @Override
  public ExecutionFrame execute(TimeExecutionWork.Dispatch dispatch, InitialUnitPreparation.Layout layout) {
    var work = dispatch.work();
    var binding = work.round().binding();
    var runner = stages.get(binding.stageId().value());
    if (runner == null || !matchesRun(binding) || !layout.digest().equals(dispatch.layoutDigest())) {
      throw new IllegalStateException("WORKER_ROUND_TARGET_MISMATCH");
    }

    // 只重建同一份固定计划、阶段和 Unit 的已确认材料。合法接管可引用此 Unit 的旧提交分支。
    if (work.history().stream().anyMatch(frame -> !sameUnit(binding, frame.round().binding()))
        || work.replayBase() != null && !sameUnit(binding, work.replayBase().anchor().round().binding())) {
      throw new IllegalStateException("WORKER_TIME_HISTORY_UNIT_MISMATCH");
    }
    var state = work.primedPrefix() == null ? runner.restore(work.replayBase(), work.history()) : primed(work);
    if (work.primedPrefix() == null && state.head() != null) releaseConsumedCopy(binding, state.head().stateSeq());
    return runner.execute(binding, VALUES.decodeTagged(work.businessKey()), work.round(), state,
        work.safeTarget(), work.inputProgress(), work.terminalBoundary(), work.timerCutoff());
  }

  private boolean matchesRun(Binding binding) {
    return command.runScope().equals(binding.runScope().value()) && command.runId().equals(binding.runId().value())
        && command.runSpecFingerprint().equals(binding.runSpecFingerprint().value());
  }

  private synchronized TimeOperatorRunner.Snapshot primed(TimeExecutionWork work) {
    var copy = work.primedPrefix();
    var owner = work.round().binding();
    var state = installed.get(owner.unitId());
    if (state == null || !copy.migrationId().equals(state.ready().migrationId())
        || !copy.through().equals(state.ready().through()) || !copy.copyDigest().equals(state.ready().copyDigest())
        || !sameUnit(owner, state.owner()) || owner.ownerEpoch() <= state.owner().ownerEpoch()
        || !work.businessKey().equals(state.businessKey())) {
      throw new IllegalStateException("WORKER_TIME_COPY_FRONTIER_CHANGED");
    }
    return state.snapshot();
  }

  private synchronized void releaseConsumedCopy(Binding owner, long knownCommitted) {
    var copy = installed.get(owner.unitId());
    // 只有后继请求带回该代次更晚的已提交材料，才可以回收预复制工作集。首个响应丢失仍可重试。
    if (copy != null && sameUnit(owner, copy.owner()) && owner.ownerEpoch() > copy.owner().ownerEpoch()
        && knownCommitted > copy.ready().through().stateSeq()) {
      installed.remove(owner.unitId());
    }
  }

  private static boolean sameUnit(Binding current, Binding prior) {
    return current.runId().equals(prior.runId()) && current.runScope().equals(prior.runScope())
        && current.stageId().equals(prior.stageId()) && current.unitId().equals(prior.unitId())
        && current.runSpecFingerprint().equals(prior.runSpecFingerprint())
        && current.timeProfile().equals(prior.timeProfile()) && current.ownerEpoch() >= prior.ownerEpoch();
  }

  @Override
  public synchronized void close() throws Exception {
    resources.close();
    installed.clear();
  }
}
