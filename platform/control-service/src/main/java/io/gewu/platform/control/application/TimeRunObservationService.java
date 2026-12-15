package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.TimeRunObservation;
import io.gewu.platform.control.domain.TimeRunObservation.*;
import io.gewu.platform.control.persistence.RunStartMapper;
import io.gewu.platform.control.persistence.TimeExecutionMapper;
import io.gewu.platform.control.persistence.TimeInputMapper;
import io.gewu.platform.control.persistence.TimeRunObservationMapper;
import io.gewu.platform.control.persistence.TimeRunObservationMapper.FrameSlice;
import io.gewu.platform.control.persistence.TimeRunObservationMapper.UnitHead;
import io.gewu.platform.plan.ExecutionFrame.Progress;
import io.gewu.platform.plan.ExecutionFrame.TimerAction;
import io.gewu.platform.plan.ExecutionFrame.TimerChange;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.ExecutionRound.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 运行概况使用一致只读快照，可用性独立于执行、恢复及交付路径。 */
@Service
@ConditionalOnProperty(name={"gewu.run-start.enabled", "gewu.time-input.enabled", "gewu.time-execution.enabled"},
    havingValue="true")
public final class TimeRunObservationService {
  private static final int MAX_UNITS = 16;
  private static final int MAX_FRAME_SLICES = 512;
  private static final int MAX_WINDOWS_PER_UNIT = 8;
  private final RunPreparationAuthority authority;
  private final RunStartMapper runs;
  private final TimeRunObservationMapper observation;
  private final TimeInputMapper sources;
  private final TimeExecutionMapper captures;
  private final TransactionTemplate snapshots;
  private final int captureCapacity;
  private final int frameDetailLimit;

  public TimeRunObservationService(RunPreparationAuthority authority, RunStartMapper runs,
      DataSource controlDataSource, SqlSessionTemplate controlSqlSession, Environment env) {
    this.authority = authority;
    this.runs = runs;
    observation = controlSqlSession.getMapper(TimeRunObservationMapper.class);
    sources = controlSqlSession.getMapper(TimeInputMapper.class);
    captures = controlSqlSession.getMapper(TimeExecutionMapper.class);
    snapshots = new TransactionTemplate(new DataSourceTransactionManager(controlDataSource));
    snapshots.setReadOnly(true);
    snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    captureCapacity = env.getProperty("gewu.run-start.sample-capture-max-effects", Integer.class,
        io.gewu.platform.control.domain.SampleExecution.MAX_CAPTURE_EFFECTS);
    frameDetailLimit = env.getProperty("gewu.time-observation.max-frame-details", Integer.class, MAX_FRAME_SLICES);
    if (frameDetailLimit < 1 || frameDetailLimit > MAX_FRAME_SLICES) {
      throw new IllegalArgumentException("TIME_OBSERVATION_FRAME_DETAIL_LIMIT_INVALID");
    }
  }

  public View read(String bearer, String space, String operation) {
    new Identity(operation);
    var viewer = authority.authorizeObservation(bearer, space);
    requireCurrent(viewer.validUntilMillis());

    return snapshots.execute(status -> {
      // 先核对精确空间和控制服务归属，再读取同一运行的各类证据。
      var row = observation.scopedRun(viewer, operation);
      if (row == null || io.gewu.platform.control.domain.RunStart.isDebugIdentity(row.requestId())) throw new RunStartException("START_REQUEST_NOT_FOUND", 404);
      var plan = row.planPayload() == null ? null : ExecutionPlanCodec.read(row.spec().frozen());
      if (plan != null && !InputProgress.usesPointTime(plan)) {
        throw new RunStartException("TIME_OBSERVATION_PROFILE_UNSUPPORTED", 409);
      }

      var inputBinding = sources.binding(operation);
      boolean continuous = plan != null && (SamplePlanAdmission.usesContinuousTime(plan)
          || SamplePlanAdmission.usesStageExchangeTime(plan));
      var analysis = continuous ? null : sources.analysisRange(operation);
      var range = analysis == null ? null : new Range(Long.toString(analysis.startMillis()), Long.toString(analysis.endMillis()));
      var cursors = inputBinding == null ? List.<InputProgress.Cursor>of() : sources.lanes(operation);
      var lanes = cursors.stream()
          .map(cursor -> new Lane(cursor.sourcePartition(), cursor.admitted(), cursor.settled(),
              millis(cursor.settledWatermarkMillis()), cursor.settledMode().name()))
          .toList();
      var retention = continuous && inputBinding != null ? sourceRetention(inputBinding, cursors) : null;
      var input = new Input(inputBinding == null ? null : inputBinding.sourceNodeId(),
          inputBinding == null ? null : millis(inputBinding.safeWatermarkMillis()),
          lanes.stream().mapToLong(Lane::admitted).sum(), lanes.stream().mapToLong(Lane::settled).sum(),
          lanes, continuous ? sources.continuousDiscards(operation).stream()
              .map(item -> new DiscardCount(item.reason(), item.count())).toList() : observation.discards(operation),
          continuous, retention);
      var heads = observation.heads(operation, MAX_UNITS);
      var totals = observation.totals(operation);
      boolean detailed = totals.committed() <= frameDetailLimit && totals.unitCount() <= MAX_UNITS;
      var frameSlices = detailed ? observation.frames(operation, frameDetailLimit + 1) : List.<FrameSlice>of();
      detailed = detailed && frameSlices.size() == totals.committed();
      var byUnit = detailed ? frameSlices.stream().collect(Collectors.groupingBy(frame -> new Key(frame.stageId(), frame.unitId())))
          : Map.<Key, List<FrameSlice>>of();
      var units = heads.stream().map(head -> unit(head, byUnit.get(new Key(head.stageId(), head.unitId())))).toList();

      int retainedCaptured = captures.captureCount(operation);
      // 多阶段帧也包含交给下游的内部结果。只有终端效果进入捕获计数，和来源是否持续无关。
      boolean trackedEffects = continuous || plan != null && SamplePlanAdmission.usesStagedTime(plan);
      var counters = trackedEffects ? captures.effectProgress(operation) : null;
      long captured = counters == null ? retainedCaptured : counters.captured();
      long releasedEffects = counters == null ? 0 : counters.released();
      Long committedEffects = detailed ? frameSlices.stream().mapToLong(FrameSlice::effects).sum() : null;
      if (trackedEffects) committedEffects = counters == null ? 0L : counters.produced();
      var gate = runs.gate(row);
      var worker = runs.workerBase(row);
      var references = runs.references(row);
      int closed = (int) references.stream().filter(ref -> ref.state() == ReferenceState.CLOSED).count();
      String gateMode = gate == null ? null : gate.mode();
      String workerState = worker == null ? null : worker.state();
      String phase = row.phase().name();
      // 已结算但旧会话未证实释放时，当前会话关闭也不能作为整体释放证明。
      boolean terminal = "COMPLETED".equals(phase) || "STOPPED".equals(phase) || "ABORTED".equals(phase);
      boolean released = terminal && closed == references.size() && (gate == null || "CLOSED".equals(gateMode))
          && (worker == null || "CLOSED".equals(workerState));
      boolean missingWatermark = lanes.stream().anyMatch(lane -> "ACTIVE".equals(lane.mode()) && lane.watermarkMillis() == null);
      var wait = TimeRunObservation.waitFor(phase, gateMode, inputBinding != null,
          missingWatermark, totals.committed() - totals.confirmed(), units.stream().anyMatch(Unit::watermarkPending),
          units.stream().anyMatch(unit -> !unit.windows().isEmpty()), committedEffects, captured, retainedCaptured >= captureCapacity);
      if (wait == Wait.INPUT && !lanes.isEmpty()
          && lanes.stream().allMatch(lane -> "ENDED".equals(lane.mode()) && lane.admitted() == lane.settled())) {
        wait = Wait.FINISH;
      }

      requireCurrent(viewer.validUntilMillis());
      return new View(new Run(operation, row.runId(), row.runScope(), row.graphId(), row.graphRevision(),
          row.runSpecFingerprint(), phase, row.reason()), Instant.now(), range, input,
          new Calculation(wait, totals.committed(), totals.confirmed(), totals.unitCount(), detailed, units),
          new Capture(committedEffects, captured, captureCapacity, committedEffects != null && committedEffects > captured
              && retainedCaptured >= captureCapacity, retainedCaptured,
              committedEffects == null ? null : committedEffects - captured, releasedEffects),
          new Release(gateMode, workerState, references.size(), closed, released));
    });
  }

  private SourceRetention sourceRetention(InputProgress.Binding binding, List<InputProgress.Cursor> cursors) {
    var policy = sources.continuousPolicy(binding.operationId());
    if (policy == null) return null;

    try {
      InputProgress.requireDependencies(binding, cursors);
      return TimeRunObservation.sourceRetention(policy.policy(), cursors, sources.retentionLanes(binding.operationId()));
    } catch (RunStartException | IllegalArgumentException invalidEvidence) {
      return null;
    }
  }

  private static Unit unit(UnitHead head, List<FrameSlice> frames) {
    var timers = new HashMap<Key, Timer>();
    Progress frontier = null;
    if (frames != null) {
      for (var frame : frames) {
        frontier = ControlJson.read(frame.progress().getBytes(StandardCharsets.UTF_8), Progress.class);
        for (var change : ControlJson.read(frame.timerChanges().getBytes(StandardCharsets.UTF_8), TimerChange[].class)) {
          var timer = change.timer();
          var id = new Key(timer.nodeId().value(), timer.timerName().value());
          if (change.action() == TimerAction.REGISTER) timers.put(id, timer);
          else timers.remove(id);
        }
      }
    }
    var windows = timers.values().stream().sorted(Comparator.comparing(timer -> timer.dueTime().instant()))
        .limit(MAX_WINDOWS_PER_UNIT)
        .map(timer -> new Window(timer.nodeId().value(), millis(timer.dueTime())))
        .toList();
    return new Unit(head.stageId(), head.unitId(), head.stateSeq(), head.confirmedSeq(), head.pendingDeliveryId() != null,
        frontier == null ? null : millis(frontier.published()), frontier == null ? null : millis(frontier.pending()),
        frontier == null ? null : millis(frontier.publicationTime()), frontier != null && frontier.finalized(),
        windows, frames == null || timers.size() > windows.size());
  }

  private record Key(String first, String second) {}

  private static String millis(TimestampValue time) {
    return time == null ? null : Long.toString(time.instant().toEpochMilli());
  }

  private static String millis(Long time) {
    return time == null ? null : time.toString();
  }

  private static void requireCurrent(long validUntil) {
    if (Instant.now().toEpochMilli() >= validUntil) throw new RunStartException("START_IDENTITY_EXPIRED", 401);
  }
}
