package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.InitialRunAuthority.DispatchRoute;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.control.domain.TimeRecovery;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.control.domain.StrictAsync;
import java.util.ArrayList;
import java.util.function.Consumer;

public final class RunStartCoordinator {
  private static final int REFERENCES_PER_ADVANCE = 4;
  private final RunStartStore store;
  private final RunPreparationAuthority authority;
  private final SamplePlanAdmission.Profile profile;
  private final WorkerPreparationAuthority worker;
  private final SampleAttemptTelemetry telemetry;
  private final SampleResultPolicy sampleResults;
  private final boolean timeExecution;
  private final boolean boundedStages;
  private final boolean strictAsync;
  private final StageReplicaDriver stageReplicas;
  private final PointAdmissionService points;

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker) {
    this(store,authority,profile,worker,null);
  }

  public RunStartCoordinator(RunStartStore store,RunPreparationAuthority authority,SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker,SampleAttemptTelemetry telemetry) {
    this(store,authority,profile,worker,telemetry,SampleResultPolicy.parse(""));
  }

  public RunStartCoordinator(RunStartStore store,RunPreparationAuthority authority,SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker,SampleAttemptTelemetry telemetry,SampleResultPolicy sampleResults) {
    this(store, authority, profile, worker, telemetry, sampleResults, false);
  }

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker, SampleAttemptTelemetry telemetry, SampleResultPolicy sampleResults, boolean timeExecution) {
    this(store, authority, profile, worker, telemetry, sampleResults, timeExecution, false);
  }

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker, SampleAttemptTelemetry telemetry, SampleResultPolicy sampleResults,
      boolean timeExecution, boolean boundedStages) {
    this(store,authority,profile,worker,telemetry,sampleResults,timeExecution,boundedStages,false);
  }

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker, SampleAttemptTelemetry telemetry, SampleResultPolicy sampleResults,
      boolean timeExecution, boolean boundedStages, boolean strictAsync) {
    this(store, authority, profile, worker, telemetry, sampleResults, timeExecution, boundedStages, strictAsync, null);
  }

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker, SampleAttemptTelemetry telemetry, SampleResultPolicy sampleResults,
      boolean timeExecution, boolean boundedStages, boolean strictAsync, StageReplicaDriver stageReplicas) {
    this(store, authority, profile, worker, telemetry, sampleResults, timeExecution, boundedStages,
        strictAsync, stageReplicas, null);
  }

  public RunStartCoordinator(RunStartStore store, RunPreparationAuthority authority, SamplePlanAdmission.Profile profile,
      WorkerPreparationAuthority worker, SampleAttemptTelemetry telemetry, SampleResultPolicy sampleResults,
      boolean timeExecution, boolean boundedStages, boolean strictAsync, StageReplicaDriver stageReplicas,
      PointAdmissionService points) {
    this.points = points;
    this.store = store;
    this.authority = authority;
    this.profile = profile;
    this.worker = worker;
    this.telemetry = telemetry;
    this.sampleResults=sampleResults;
    this.timeExecution=timeExecution;
    this.boundedStages=boundedStages;
    this.strictAsync=strictAsync;
    this.stageReplicas = stageReplicas;
  }

  /** 调试实例复用正式存储与 Worker，将上游授权和引用用途固定为 DEBUG_RUN。 */
  public RunStartCoordinator withDebugAuthority(RunPreparationAuthority debugAuthority) {
    return new RunStartCoordinator(store, debugAuthority, profile, worker, telemetry, sampleResults,
        timeExecution, boundedStages, strictAsync);
  }

  /** 两次只读检查都从服务端重新取证，不写运行记录，也不把上次检查当作令牌。 */
  public PointAdmission.Decision admission(String bearer, String space, Command command, PointAdmission.Phase phase) {
    var actor = authority.authorize(bearer, space);
    var plan = ExecutionPlanCodec.read(authority.plan(bearer, actor, command));
    if (!plan.planFingerprint().value().equals(command.planFingerprint())) {
      throw new RunStartException("GRAPH_PLAN_CHANGED", 409);
    }
    return checkPoints(bearer, actor, plan, phase);
  }

  PointAdmission.Host pointHost() { return requireWorker().pointHost(); }

  private PointAdmission.Decision checkPoints(String bearer, Actor actor, ExecutionPlan plan, PointAdmission.Phase phase) {
    if (points == null) throw new RunStartException("ASSET_SERVICE_UNAVAILABLE", 503);
    return points.check(bearer, actor, plan, phase, () -> requireWorker().pointHost());
  }

  private void requirePointStart(String bearer, Actor actor, ExecutionPlan plan) {
    if (!PointAdmission.uses(plan)) return;
    var result = checkPoints(bearer, actor, plan, PointAdmission.Phase.START);
    if (!"STARTABLE".equals(result.code())) {
      throw new RunStartException(result.code(), "WAITING_CAPACITY".equals(result.code()) ? 429 : 409);
    }
  }

  public Row submit(String bearer, String space, Command command) {
    return store.accept(authority.authorize(bearer, space), command);
  }

  public Row fresh(String bearer,String space,Command command) {
    return store.acceptFresh(authority.authorize(bearer,space),command);
  }

  public Row resume(String bearer,String space,String sourceRequestId,SampleResume.Request request) {
    return store.acceptResume(authority.authorize(bearer,space),sourceRequestId,request);
  }

  public Row query(String bearer, String space, String request) {
    return store.find(authority.authorize(bearer, space), request);
  }

  public InputProgress.View registerTimeInput(String bearer, String space, String request,
      InputProgress.RegistrationRequest registration) {
    var actor = authority.authorize(bearer, space);
    var row = store.find(actor, request);
    if (row.phase() == Phase.ACCEPTED) {
      var frozen = authority.plan(bearer, actor, row.command());
      var plan = ExecutionPlanCodec.read(frozen);
      requirePointStart(bearer, actor, plan);
      InputProgress.source(plan);
      if (SamplePlanAdmission.usesBoundedStageTime(plan)) validateSample(frozen);
      row = store.fix(actor, row, Spec.from(row.command(), frozen));
    } else if (row.planPayload() != null && SamplePlanAdmission.usesBoundedStageTime(ExecutionPlanCodec.read(row.spec().frozen()))) {
      validateSample(row.spec().frozen());
    }
    return store.registerTimeInput(actor, row, registration);
  }

  public InputProgress.View readTimeInput(String bearer, String space, String request) {
    var actor = authority.authorize(bearer, space);
    return store.readTimeInput(actor, store.find(actor, request));
  }

  public InputProgress.Receipt admitTimeInput(String bearer, String space, String request, InputProgress.Request input) {
    var actor = authority.authorize(bearer, space);
    return store.admitTimeInput(actor, store.find(actor, request), input);
  }

  public InputProgress.Receipt readTimeInputReceipt(String bearer, String space, String request, String deliveryId) {
    var actor = authority.authorize(bearer, space);
    return store.readTimeInputReceipt(actor, store.find(actor, request), deliveryId);
  }

  public InputProgress.SegmentPage timeSegments(String bearer, String space, String request,
      String laneId, long afterSegment, int limit) {
    var actor = authority.authorize(bearer, space);
    return store.timeSegments(actor, store.find(actor, request), laneId, afterSegment, limit);
  }

  public InputProgress.ReplayPage replayTimeSegment(String bearer, String space, String request,
      String laneId, long segment, long afterPosition, int limit) {
    var actor = authority.authorize(bearer, space);
    return store.replayTimeSegment(actor, store.find(actor, request), laneId, segment, afterPosition, limit);
  }

  public TimeExecution.Retention timeRetention(String bearer, String space, String request) {
    var actor = authority.authorize(bearer, space);
    return store.timeRetention(actor, store.find(actor, request));
  }

  public TimeExecution.Compaction compactTimeRetention(String bearer, String space, String request,
      TimeExecution.CompactRequest compact) {
    var actor = authority.authorize(bearer, space);
    return store.compactTimeRetention(actor, store.find(actor, request), compact);
  }

  public TimeExecution.Retention releaseTimeCaptures(String bearer, String space, String request) {
    var actor = authority.authorize(bearer, space);
    return store.releaseTimeCaptures(actor, store.find(actor, request));
  }

  public Snapshot activateTime(String bearer, String space, String request) {
    var client = requireWorker();
    var actor = authority.authorize(bearer, space);
    var row = store.find(actor, request);
    var issued = store.worker(actor, row);
    if (issued == null) throw new RunStartException("WORKER_OPERATORS_NOT_PREPARED", 409);
    return store.activateTime(actor, row, client.prepareUnits(workerWire(actor, row, issued, client.identity())));
  }

  public TimeExecution.Advance advanceTime(String bearer, String space, String request) {
    var actor = authority.authorize(bearer, space);
    return advanceTime(actor,store.find(actor,request));
  }

  record TimeAdvance(TimeExecution.Advance result, boolean mayEmitBusinessData) {}

  TimeExecution.Advance advanceTime(Actor actor, Row row) {
    return advanceTimeWithOutputHint(actor, row).result();
  }

  TimeAdvance advanceTimeWithOutputHint(Actor actor, Row row) {
    return executeIssuedTime(actor, row, store.issueTimeFrame(actor, row));
  }

  int advanceKafkaTime(Actor actor, Row row, int batchLimit, Consumer<TimeAdvance> onAdvance) {
    if (batchLimit == 1) return reportTimeAdvance(advanceTimeWithOutputHint(actor, row), onAdvance);

    var issued = store.issueKafkaTimeBatch(actor, row, batchLimit);
    var first = issued.get(0);
    if (issued.size() == 1) return reportTimeAdvance(executeIssuedTime(actor, row, first), onAdvance);

    var bindings = issued.stream().map(item -> item.work().round().binding()).toList();
    var route = store.readTimeBatchRoute(actor, row, bindings);
    var request = new TimeDataBatch(issued.stream().map(item -> initialTimeDispatch(row, route, item.work())).toList());
    TimeDataBatch.Result response;
    try {
      response = requireWorker().executeTimeBatch(request);
    } catch (RunStartException rejected) {
      // 批次只产生候选。回执丢失或批次无法执行时，按原身份重新核对并计算队首。
      if (!Thread.currentThread().isInterrupted() && (rejected.status() == 404 || rejected.status() == 413
          || rejected.status() == 422 || "WORKER_PREPARATION_RESULT_UNKNOWN".equals(rejected.code()))) {
        return reportTimeAdvance(executeIssuedTime(actor, row, first), onAdvance);
      }
      throw rejected;
    }

    var frames = response.frames();
    if (frames.size() != issued.size()) throw new RunStartException("WORKER_ROUND_RESULT_MISMATCH", 502);
    for (int index = 0; index < issued.size(); index++) {
      if (!issued.get(index).work().round().equals(frames.get(index).round())) {
        throw new RunStartException("WORKER_ROUND_RESULT_MISMATCH", 502);
      }
    }

    if (Thread.currentThread().isInterrupted()) return 0;

    if (frames.stream().allMatch(frame -> frame.outputs().isEmpty())) {
      try {
        store.commitKafkaStateBatch(actor, row, issued, response);
      } catch (RunStartException rejected) {
        if ("TIME_EXECUTION_COMMIT_PERMIT_EXPIRED".equals(rejected.code()) && !Thread.currentThread().isInterrupted()) {
          // 明确过期已回滚整批。从持久 Lane 按新许可单独推进队首。
          return reportTimeAdvance(advanceTimeWithOutputHint(actor, row), onAdvance);
        }
        throw rejected;
      }
      if (!Thread.currentThread().isInterrupted()) store.confirmKafkaStateBatch(actor, row, response);
      return frames.size();
    }

    // 带输出的批次保留原交接顺序，逐项完成提交、R 与捕获。
    int processed = 0;
    while (processed < issued.size() && !Thread.currentThread().isInterrupted()) {
      onAdvance.accept(commitTimeCandidate(actor, row, issued.get(processed), frames.get(processed)));
      processed++;
    }
    return processed;
  }

  private static int reportTimeAdvance(TimeAdvance advance, Consumer<TimeAdvance> onAdvance) {
    if ("WAITING".equals(advance.result().state())) return 0;
    onAdvance.accept(advance);
    return 1;
  }

  private TimeAdvance executeIssuedTime(Actor actor, Row row, TimeExecution.Issued issued) {
    if (issued.committed() != null) {
      var committed = issued.committed();
      // 重启接续只取得已提交帧的引用。未知载荷继续走原捕获校验。
      return new TimeAdvance(new TimeExecution.Advance("AWAITING_CONFIRMATION", committed.binding(),
          new TimeExecution.Receipt(committed.frame(), false)), true);
    }
    var work = issued.work();
    if (work == null) {
      String state = issued.sourceSettled() ? "SOURCE_PROGRESS_SETTLED" : "WAITING";
      return new TimeAdvance(new TimeExecution.Advance(state, null, null), false);
    }

    var route = store.readTimeDispatchRoute(actor, row, work.round().binding());
    var owner = route.owner();
    var gate = route.gate();
    ExecutionFrame frame;

    if (!gate.usesInitialWorker(owner)) {
      if (stageReplicas == null) throw new RunStartException("STAGE_REPLICA_NOT_READY", 409);
      frame = stageReplicas.executeTime(actor, row, owner, work);
    } else {
      frame = requireWorker().executeTime(initialTimeDispatch(row, route, work));
    }
    return commitTimeCandidate(actor, row, issued, frame);
  }

  private static TimeExecutionWork.Dispatch initialTimeDispatch(Row row, DispatchRoute route, TimeExecutionWork work) {
    var prepared = route.initialCommand();
    var gate = route.gate();
    var owner = route.owner();
    if (prepared == null || !prepared.operationId().equals(row.operationId())
        || !prepared.commandId().equals(gate.commandId()) || !prepared.sessionId().equals(gate.sessionId())
        || !prepared.workerId().equals(owner.workerId()) || !prepared.sessionId().equals(owner.sessionId())) {
      throw new RunStartException("WORKER_OPERATORS_NOT_PREPARED", 409);
    }
    return new TimeExecutionWork.Dispatch(gate.commandId(), gate.sessionId(), prepared.commandDigest(),
        gate.layoutDigest(), work);
  }

  private TimeAdvance commitTimeCandidate(Actor actor, Row row, TimeExecution.Issued issued, ExecutionFrame frame) {
    // 提交许可保留在本次协调调用。Worker 超时或控制重启时，从原 Lane 和帧再签发。
    var work = issued.work();
    var receipt = store.commitTimeFrame(actor, row, work, frame, issued.permit());
    boolean emitsData = frame.outputs().stream().anyMatch(output -> output.kind() == ExecutionFrame.OutputKind.DATA);
    return new TimeAdvance(new TimeExecution.Advance("COMMITTED", work.round().binding(), receipt), emitsData);
  }

  public TimeExecution.Receipt confirmTime(String bearer, String space, String request, TimeExecution.Confirmation confirmation) {
    var actor = authority.authorize(bearer, space);
    return store.confirmTimeFrame(actor, store.find(actor, request), confirmation.binding(), confirmation.frame());
  }

  public TimeRecovery.Reply beginTimeRecovery(String bearer, String space, String request, TimeRecovery.Request recovery) {
    var actor = authority.authorize(bearer, space);
    return beginTimeRecovery(actor,store.find(actor,request),recovery);
  }

  WorkerPreparation.IdentityProof debugWorker() { return requireWorker().identity(); }

  TimeRecovery.Reply beginTimeRecovery(Actor actor, Row row, TimeRecovery.Request recovery) {
    try {
      return store.beginTimeRecovery(actor, row, recovery, null);
    } catch (RunStartException missingTarget) {
      if (!"TIME_RECOVERY_TARGET_REQUIRED".equals(missingTarget.code())) throw missingTarget;
    }
    return store.beginTimeRecovery(actor, row, recovery, requireWorker().identity());
  }

  public TimeRecovery.Reply readTimeRecovery(String bearer, String space, String request, String recoveryId) {
    var actor = authority.authorize(bearer, space);
    return store.readTimeRecovery(actor, store.find(actor, request), recoveryId);
  }

  public TimeRecovery.Reply advanceTimeRecovery(String bearer, String space, String request, String recoveryId) {
    var actor = authority.authorize(bearer, space);
    return advanceTimeRecovery(actor,store.find(actor,request),recoveryId);
  }

  TimeRecovery.Reply advanceTimeRecovery(Actor actor,Row row,String recoveryId) {
    var prepared = store.prepareTimeRecovery(actor, row, recoveryId);
    if (prepared.decision().state() != TimeRecovery.State.FENCED) {
      return store.readTimeRecovery(actor, row, recoveryId);
    }
    var client = requireWorker();
    var wire = workerWire(actor, row, prepared.candidate(), client.identity());
    var receipt = client.query(wire);
    if (receipt == null) receipt = client.prepare(wire);
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state())) {
      throw new RunStartException("TIME_RECOVERY_WORKER_NOT_READY", 409);
    }
    var ready = client.prepareUnits(wire);
    var rehearsed = new ArrayList<io.gewu.platform.plan.ExecutionFrame>();
    // 此处仅计算候选，旧绑定的帧只能作为对照。只有下一步的围栏事务可以授予新执行权。
    for (var replay : prepared.rehearsals()) {
      var dispatch = new TimeExecutionWork.Dispatch(wire.commandId(), wire.sessionId(), wire.digest(),
          io.gewu.platform.plan.InitialUnitPreparation.Layout.from(wire).digest(), replay.work());
      rehearsed.add(client.executeTime(dispatch));
    }
    return store.activateTimeRecovery(actor, row, recoveryId, receipt, ready, rehearsed);
  }

  public Snapshot changeTimePause(String bearer, String space, String request, long expectedGateRevision,
      String runSpecFingerprint, boolean pause) {
    var actor = authority.authorize(bearer, space);
    return store.changeTimePause(actor, store.find(actor, request), expectedGateRevision, runSpecFingerprint, pause);
  }

  public Row stopTime(String bearer, String space, String request, long expectedGateRevision, String runSpecFingerprint) {
    var actor = authority.authorize(bearer, space);
    var row = store.beginTimeStop(actor, store.find(actor, request), expectedGateRevision, runSpecFingerprint);
    if (row.phase() == Phase.STOPPED) return row;
    if (stageReplicas != null && !stageReplicas.closeBatch(actor, row, REFERENCES_PER_ADVANCE)) return row;
    long stopRevision = Math.incrementExact(expectedGateRevision);
    closeOrInvalidateTimeWorker(actor, row, store.timeClosingWorker(actor, row, stopRevision));
    return store.finishTimeStop(actor, row, stopRevision);
  }

  public TimeExecution.CaptureReceipt captureTime(String bearer, String space, String request, TimeExecution.Confirmation confirmation) {
    var actor = authority.authorize(bearer, space);
    return store.captureTimeFrame(actor, store.find(actor, request), confirmation);
  }

  public Row finishTime(String bearer, String space, String request) {
    var actor = authority.authorize(bearer, space);
    return finishTime(actor,store.find(actor,request));
  }

  Row finishTime(Actor actor, Row row) {
    var frozen = store.freezeTimeCompletion(actor, row);
    if (frozen.phase() == Phase.COMPLETED) return frozen;
    closeOrInvalidateTimeWorker(actor, frozen, store.timeClosingWorker(actor, frozen, null));
    if (store.hasTimeWorkerRetirements(actor, frozen)) return store.holdTimeCompletion(actor, frozen);
    return releaseRunResources(actor, frozen) ? store.finishTimeCompletion(actor, frozen) : frozen;
  }

  private void closeOrInvalidateTimeWorker(Actor actor, Row row, WorkerCommand command) {
    if (command == null || WorkerPreparation.Receipt.CLOSED.equals(command.state())
        || store.timeWorkerRetired(actor, row, command)) return;

    var client = requireWorker();
    var target = client.identity();
    if (command.sessionId().equals(target.sessionId())) {
      store.recordWorkerClosed(actor, row, client.close(workerWire(actor, row, command, target)));
    } else {
      // 网络失败继续保留停止意图。只有取到固定端点的不同会话后才持久记录执行失效。
      store.invalidateTimeWorker(actor, row, command, target);
    }
  }

  public TimeExecution.Results readTimeResults(String bearer, String space, String request, int limit) {
    return store.readTimeResults(resultReader(bearer, space), request, limit, sampleResults);
  }

  public TimeExecution.Results readScopedTimeResults(String bearer, String space, String operation, int limit) {
    return store.readScopedTimeResults(resultReader(bearer, space), operation, limit, sampleResults);
  }

  public Row prepare(String bearer, String space, String request) {
    Actor actor = authority.authorize(bearer, space);
    Row row = store.find(actor, request);
    if (row.phase() == Phase.ABORTING) return settleAbort(actor, row);
    boolean continuing = row.phase() == Phase.PREPARING;
    if (row.phase() == Phase.ACCEPTED) {
      var frozen = authority.plan(bearer, actor, row.command());
      requirePointStart(bearer, actor, ExecutionPlanCodec.read(frozen));
      validateSample(frozen);
      row = store.fix(actor, row, Spec.from(row.command(), frozen));
    }
    if (row.phase() != Phase.PREPARING) return row;
    var fixed = row.spec().frozen();
    if (continuing && PointAdmission.uses(ExecutionPlanCodec.read(fixed))) {
      // 准备接续可能跨越撤权、目录变更或资源等待，必须按原命令重新核验，不能替换已固定的正文。
      var refreshed = authority.plan(bearer, actor, row.command());
      if (!fixed.equals(refreshed)) throw new RunStartException("GRAPH_PLAN_CHANGED", 409);
      requirePointStart(bearer, actor, ExecutionPlanCodec.read(refreshed));
    }
    validateSample(fixed);
    int advanced = 0;
    for (Reference reference : store.references(actor, row)) {
      if (reference.state() != ReferenceState.PENDING) continue;
      if (advanced == REFERENCES_PER_ADVANCE) return row;
      row = store.find(actor, request);
      if (row.phase() != Phase.PREPARING) return row;
      // 超时后先查远端原引用，只有明确不存在才用已持久化的原请求再提交。
      var origin=store.resumePackage(actor,row,reference);
      if (origin==null) {
        if (!authority.acquired(row,reference)) authority.acquire(bearer,row,reference);
      } else if (!authority.acquiredRecovered(row,reference,origin)) {
        authority.acquireRecovered(bearer,row,reference,origin);
      }
      row = store.recordAcquired(actor, row, reference);
      advanced++;
    }
    return store.markPrepared(actor, row);
  }

  public Row cancel(String bearer, String space, String request) {
    Actor actor = authority.authorize(bearer, space);
    var row = store.find(actor,request);
    if (row.planPayload()!=null && StrictAsyncPlan.uses(ExecutionPlanCodec.read(row.spec().frozen()))) {
      if (row.phase()==Phase.COMPLETED || row.phase()==Phase.FINISHED_HELD || row.phase()==Phase.ABORTED) return row;
      Gate gate;
      try {
        gate = store.readInitialAuthority(actor,row).gate();
      } catch (RunStartException absent) {
        if (!"INITIAL_AUTHORITY_NOT_FOUND".equals(absent.code())) throw absent;
        gate=null;
      }
      if (gate!=null && (Gate.RUNNING.equals(gate.mode()) || Gate.PAUSED.equals(gate.mode()))) {
        long revision = row.phase()==Phase.STOPPING || row.phase()==Phase.STOPPED ? gate.revision()-1 : gate.revision();
        return stopTime(bearer,space,request,revision,row.runSpecFingerprint());
      }
    }
    return settleAbort(actor, store.beginAbort(actor,row,"USER_CANCELLED"));
  }

  public Snapshot activateStrict(String bearer,String space,String request) {
    var a=authority.authorize(bearer,space);
    return store.activateStrict(a,store.find(a,request));
  }
  public StrictAsync.View admitStrict(String bearer,String space,String request,StrictAsync.Input input) {
    var a=authority.authorize(bearer,space);
    return store.admitStrict(a,store.find(a,request),input);
  }
  public StrictAsync.View readStrict(String bearer,String space,String request,String delivery) {
    var a=authority.authorize(bearer,space);
    return store.readStrict(a,store.find(a,request),delivery);
  }
  public StrictAsync.PendingPage pendingStrict(String bearer,String space,String request) {
    var a=authority.authorize(bearer,space);
    return store.pendingStrict(a,store.find(a,request));
  }
  public StrictAsync.View markStrict(String bearer,String space,String request,StrictAsync.Marker marker) {
    var a=authority.authorize(bearer,space);
    return store.markStrict(a,store.find(a,request),marker);
  }
  public StrictAsync.Results strictResults(String bearer,String space,String request,String delivery) {
    return store.strictResults(resultReader(bearer,space),request,delivery,sampleResults);
  }
  public StrictAsync.View advanceStrict(String bearer,String space,String request,String delivery) {
    var a=authority.authorize(bearer,space);
    return advanceStrict(a,store.find(a,request),delivery);
  }
  StrictAsync.View advanceStrict(Actor a,Row r,String delivery) {
    var step=store.nextStrict(a,r,delivery);
    var candidate=strictCandidate(step);
    // 每次只执行持久状态决定的一步，网络等待期间不持运行行锁，别的 Unit 仍可推进。
    if (step.start()!=null) return store.commitStrictStart(a,r,step.start(),candidate.start());
    if (step.attempt()!=null) return store.receiveStrict(a,r,step.attempt(),candidate.outcome());
    if (step.complete()!=null) return store.commitStrictEnd(a,r,step.complete(),candidate.end());
    if (step.timer()!=null) return store.commitStrictTimer(a,r,delivery,step.timer(),candidate.timer());
    return step.view();
  }
  StrictAsync.Candidate strictCandidate(StrictAsync.Step step) {
    if (step.start() == null && step.attempt() == null && step.complete() == null && step.timer() == null) {
      return new StrictAsync.Candidate(null, null, null, null);
    }
    var client = step.workerId() == null ? requireWorker() : requireStageReplicas().strictWorker(step.workerId());
    return new StrictAsync.Candidate(step.start()==null ? null : client.startStrict(step.start()),
        step.attempt()==null ? null : client.executeStrict(step.attempt()),
        step.complete()==null ? null : client.completeStrict(step.complete()),
        step.timer()==null ? null : client.fireStrict(step.timer()));
  }

  private StageReplicaDriver requireStageReplicas() {
    if (stageReplicas == null) throw new RunStartException("STAGE_REPLICA_NOT_READY", 409);
    return stageReplicas;
  }

  public WorkerCommand prepareWorker(String bearer,String space,String request) {
    var client = requireWorker();
    var actor = authority.authorize(bearer,space);
    var row = store.find(actor,request);
    var target = client.identity();
    var issued = store.reserveWorker(actor,row,target);
    var wire = workerWire(actor,row,issued,target);
    var receipt = client.query(wire);
    if (receipt==null) {
      if (!issued.state().equals("ISSUED")) throw new RunStartException("WORKER_READY_PROOF_LOST",409);
      receipt = client.prepare(wire);
    }
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state()))
      throw new RunStartException("WORKER_PREPARATION_NOT_READY",409);
    return store.recordWorkerReady(actor,row,receipt);
  }

  public Snapshot armInitialUnits(String bearer,String space,String request) {
    var client = requireWorker();
    var actor = authority.authorize(bearer,space);
    var row = store.find(actor,request);
    if (row.phase()!=Phase.PREPARED) throw new RunStartException("START_NOT_PREPARED",409);
    try {
      // 查询原持久决定可恢复已提交应答，返回的会话身份仍是历史证据。
      var prior = store.readInitialAuthority(actor,row);
      if (!Gate.PREPARING.equals(prior.gate().mode())) throw new RunStartException("START_NOT_PREPARED",409);
      return prior;
    } catch (RunStartException missing) {
      if (missing.status()!=404 || !missing.code().equals("INITIAL_AUTHORITY_NOT_FOUND")) throw missing;
    }
    var issued = store.worker(actor,row);
    if (issued==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(issued.state()))
      throw new RunStartException("WORKER_OPERATORS_NOT_PREPARED",409);
    var wire = workerWire(actor,row,issued,client.identity());
    // 同一 Worker 命令重复登记只返回原拓扑。数据库仍需在提交前重新核对取消及引用。
    return store.armInitialUnits(actor,row,client.prepareUnits(wire));
  }

  public Snapshot readInitialAuthority(String bearer,String space,String request) {
    var actor = authority.authorize(bearer,space);
    return store.readInitialAuthority(actor,store.find(actor,request));
  }

  public SampleInput.Receipt stageSample(String bearer,String space,String request,SampleInput.Candidate candidate) {
    var actor = authority.authorize(bearer,space);
    return store.stageSample(actor,store.find(actor,request),candidate);
  }

  public SampleInput.Receipt readSample(String bearer,String space,String request) {
    var actor = authority.authorize(bearer,space);
    return store.readSample(actor,store.find(actor,request));
  }

  public SampleIngress.Ready registerSampleIngress(String bearer,String space,String request) {
    var actor = authority.authorize(bearer,space);
    return store.registerSampleIngress(actor,store.find(actor,request));
  }

  public SampleIngress.Ready readSampleIngress(String bearer,String space,String request) {
    var actor = authority.authorize(bearer,space);
    return store.readSampleIngress(actor,store.find(actor,request));
  }

  public SampleIngress.Receipt admitSample(String bearer,String space,String request,int position) {
    var actor = authority.authorize(bearer,space);
    var row=store.find(actor,request);
    if (telemetry!=null) telemetry.record(row.operationId(),SampleAttemptTelemetry.Kind.INGRESS_REQUEST);
    return store.admitSample(actor,row,position);
  }

  public SampleIngress.Receipt readSampleAdmission(String bearer,String space,String request,int position) {
    var actor = authority.authorize(bearer,space);
    return store.readSampleAdmission(actor,store.find(actor,request),position);
  }

  public Snapshot activateSample(String bearer,String space,String request) {
    var client=requireWorker();
    var actor=authority.authorize(bearer,space);
    var row=store.find(actor,request);
    var current=store.readInitialAuthority(actor,row);
    if (Gate.RUNNING.equals(current.gate().mode())) return current;
    if (!Gate.PREPARING.equals(current.gate().mode())) throw new RunStartException("SAMPLE_UNIT_AUTHORITY_REQUIRED",409);
    var command=store.worker(actor,row);
    if (command==null) throw new RunStartException("WORKER_OPERATORS_NOT_PREPARED",409);
    return store.activateSample(actor,row,client.prepareUnits(workerWire(actor,row,command,client.identity())));
  }

  public SampleExecution.Progress executeSample(String bearer,String space,String request,int position) {
    var actor=authority.authorize(bearer,space);
    return executePosition(actor,store.find(actor,request),position);
  }

  SampleExecution.Progress executePosition(Actor actor,Row row,int position) {
    var client=requireWorker();
    var issued=store.issueSampleFrame(actor,row,position);
    var frame=issued.frame();
    if (!SampleExecution.ISSUED.equals(frame.state())) return frame.progress();
    // 到期或结果未知时，当前授权调用从原帧签发新提交许可，Worker 仍使用同一轮次和输入。
    var work=frame.work();
    if (telemetry!=null) telemetry.record(row.operationId(),SampleAttemptTelemetry.Kind.WORKER_ROUND_REQUEST);
    return store.commitSampleFrame(actor,row,work,client.execute(work),issued.permit());
  }

  public SampleExecution.Progress confirmSample(String bearer,String space,String request,int position,String expectedWorkDigest) {
    var actor=authority.authorize(bearer,space);
    return store.confirmSampleFrame(actor,store.find(actor,request),position,expectedWorkDigest);
  }

  public SampleExecution.Progress readSampleFrame(String bearer,String space,String request,int position) {
    var actor=authority.authorize(bearer,space);
    return store.readSampleFrame(actor,store.find(actor,request),position);
  }

  public SampleExecution.Captured captureSample(String bearer,String space,String request,int position) {
    var actor=authority.authorize(bearer,space);
    SampleResultPolicy.Reader reader=null;
    if(sampleResults.enabled()) {
      try {
        reader=authority.authorizeSampleResults(bearer,space);
      } catch (RunStartException denied) {
        if(denied.status()!=403) throw denied;
      }
    }
    if(reader!=null && (!reader.actorId().equals(actor.actorId()) || !reader.tenantId().equals(actor.tenantId())
        || !reader.orgId().equals(actor.orgId()) || !reader.spaceId().equals(actor.spaceId())
        || !reader.serviceActor().equals(actor.serviceActor())))
      throw new RunStartException("SAMPLE_RESULT_SCOPE_MISMATCH",403);
    var captured=store.captureSample(actor,store.find(actor,request),position);
    // 写入和读取载荷分别授权。仅有控制权限时，仍返回帧状态和输出数量。
    if(reader==null) return new SampleExecution.Captured(captured.frame(),java.util.List.of());
    return store.readSampleCapture(reader,request,position,sampleResults);
  }

  public SampleExecution.Captured readSampleCapture(String bearer,String space,String request,int position) {
    return store.readSampleCapture(resultReader(bearer,space),request,position,sampleResults);
  }

  public SampleRecovery.Reply beginSampleRecovery(String bearer,String space,String request,String recoveryId,long expectedRevision) {
    var actor=authority.authorize(bearer,space);
    var row=store.find(actor,request);
    try {
      var original=store.readSampleRecovery(actor,row,recoveryId);
      if (original.expectedGateRevision()!=expectedRevision) throw new RunStartException("SAMPLE_RECOVERY_REQUEST_CONFLICT",409);
      return original.reply();
    } catch (RunStartException absent) {
      if (!absent.code().equals("SAMPLE_RECOVERY_NOT_FOUND")) throw absent;
    }
    return store.beginSampleRecovery(actor,row,recoveryId,expectedRevision,requireWorker().identity()).reply();
  }

  public SampleRecovery.Reply readSampleRecovery(String bearer,String space,String request,String recoveryId) {
    var actor=authority.authorize(bearer,space);
    return store.readSampleRecovery(actor,store.find(actor,request),recoveryId).reply();
  }

  public SampleRecovery.Reply advanceSampleRecovery(String bearer,String space,String request,String recoveryId) {
    var actor=authority.authorize(bearer,space);
    var row=store.find(actor,request);
    var existing=store.readSampleRecovery(actor,row,recoveryId);
    if (!existing.pending()) return existing.reply();
    var client=requireWorker();
    var wire=workerWire(actor,row,existing.candidate(),client.identity());
    // 候选命令在围栏事务中固定。准备回执丢失时只查询或重试该命令。
    var receipt=client.query(wire);
    if (receipt==null) receipt=client.prepare(wire);
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state()))
      throw new RunStartException("SAMPLE_RECOVERY_WORKER_NOT_READY",409);
    return store.activateSampleRecovery(actor,row,recoveryId,receipt,client.prepareUnits(wire)).reply();
  }

  public SamplePause.Progress beginSamplePause(String bearer,String space,String request,String pauseId,long expectedRevision) {
    var actor=authority.authorize(bearer,space);
    return store.beginSamplePause(actor,store.find(actor,request),pauseId,expectedRevision);
  }

  public SamplePause.Progress readSamplePause(String bearer,String space,String request,String pauseId) {
    var actor=authority.authorize(bearer,space);
    return store.readSamplePause(actor,store.find(actor,request),pauseId);
  }

  public SamplePause.Progress advanceSamplePause(String bearer,String space,String request,String pauseId) {
    var actor=authority.authorize(bearer,space);
    var run=store.find(actor,request);
    var progress=store.readSamplePause(actor,run,pauseId);
    if (progress.phase()!=SamplePause.Phase.PAUSING) return progress;
    if (progress.confirmedPosition()<progress.issuedPosition()) {
      int position=progress.confirmedPosition()+1;
      try {
        // 暂停只负责使原轮次达到 R。已确认的输出继续由独立交付入口处理。
        var frame=executePosition(actor,run,position);
        store.confirmSampleFrame(actor,run,position,frame.workDigest());
      } catch (RunStartException blocked) {
        if (!blocked.code().equals("SAMPLE_RUN_GATE_CLOSED")) throw blocked;
        var current=store.readSamplePause(actor,run,pauseId);
        if (current.phase()!=SamplePause.Phase.PAUSING) return current;
        throw blocked;
      }
    }
    return store.settleSamplePause(actor,run,pauseId);
  }

  public SamplePause.Progress resumeSamplePause(String bearer,String space,String request,String pauseId) {
    var actor=authority.authorize(bearer,space);
    var run=store.find(actor,request);
    var progress=store.readSamplePause(actor,run,pauseId);
    if (progress.phase()==SamplePause.Phase.RESUMED) return progress;
    if (progress.phase()!=SamplePause.Phase.PAUSED) throw new RunStartException("SAMPLE_PAUSE_NOT_RESUMABLE",409);
    var client=requireWorker();
    var original=store.worker(actor,run);
    if (original==null) throw new RunStartException("SAMPLE_PAUSE_WORKER_NOT_READY",409);
    var wire=workerWire(actor,run,original,client.identity());
    var receipt=client.query(wire);
    if (receipt==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state()))
      throw new RunStartException("SAMPLE_PAUSE_WORKER_NOT_READY",409);
    return store.resumeSamplePause(actor,run,pauseId,receipt,client.prepareUnits(wire));
  }

  public SampleTermination.Progress beginSampleTermination(String bearer,String space,String request,SampleTermination.Reason reason) {
    var actor=authority.authorize(bearer,space);
    return store.beginSampleTermination(actor,store.find(actor,request),reason);
  }

  public SampleTermination.Progress readSampleTermination(String bearer,String space,String request) {
    var actor=authority.authorize(bearer,space);
    return store.readSampleTermination(actor,store.find(actor,request));
  }

  public SampleTermination.Progress advanceSampleTermination(String bearer,String space,String request) {
    var actor=authority.authorize(bearer,space);
    return advanceSampleTermination(actor,store.find(actor,request));
  }

  SampleTermination.Progress advanceSampleTermination(Actor actor,Row row) {
    var progress=store.readSampleTermination(actor,row);
    if (Gate.RECOVERING.equals(progress.gateMode())) return progress;
    if (progress.capturedPositions()<progress.decision().cutoff()) {
      int position=progress.capturedPositions()+1;
      try {
        var frame=executePosition(actor,row,position);
        store.confirmSampleFrame(actor,row,position,frame.workDigest());
        store.captureSample(actor,row,position);
      } catch (RunStartException blocked) {
        if (!blocked.code().equals("SAMPLE_RUN_GATE_CLOSED")) throw blocked;
        var current=store.readSampleTermination(actor,row);
        if (Gate.RECOVERING.equals(current.gateMode())) return current;
        if (current.capturedPositions()<position) throw blocked;
      }
      // 每次控制请求最多驱动一条已接管输入；结果未知时原帧、切点和引用都保留。
      return store.readSampleTermination(actor,row);
    }
    var frozen=store.freezeSampleTermination(actor,row);
    if (frozen.phase()==Phase.STOPPING) {
      boolean protectedStop=progress.decision().reason()!=SampleTermination.Reason.STOP || protectSampleCheckpoint(actor,frozen);
      if (protectedStop && releaseRunResources(actor,frozen)) store.finishSampleTermination(actor,frozen);
    }
    return store.readSampleTermination(actor,row);
  }

  public SampleCheckpoint.Progress readSampleCheckpoint(String bearer,String space,String request) {
    var actor=authority.authorize(bearer,space);
    return store.readSampleCheckpoint(actor,store.find(actor,request));
  }

  private boolean protectSampleCheckpoint(Actor actor,Row row) {
    var progress=store.readSampleCheckpoint(actor,row);
    int advanced=0;
    for (var ref : progress.references()) {
      if (ref.state()!=SampleCheckpoint.State.PENDING) continue;
      if (advanced==REFERENCES_PER_ADVANCE) return false;
      // 先按本地已固定的用途身份查询。远端回执未知时维持旧 RUN 保护，直到新用途得到证明。
      var proof=authority.queryRecovery(row,progress,ref);
      if (proof==null) proof=authority.protectRecovery(row,progress,ref);
      if (!"ACTIVE".equals(proof.state())) throw new RunStartException("SAMPLE_CHECKPOINT_REFERENCE_INACTIVE",409);
      progress=store.recordSampleCheckpointReference(actor,row,ref.referenceId(),proof);
      advanced++;
    }
    return progress.phase()==SampleCheckpoint.Phase.READY;
  }

  public SampleCheckpoint.Progress discardSampleCheckpoint(String bearer,String space,String request) {
    var actor=authority.authorize(bearer,space);
    var row=store.find(actor,request);
    var progress=store.beginDiscardSampleCheckpoint(actor,row);
    int advanced=0;
    for (var ref : progress.references()) {
      if (ref.state()==SampleCheckpoint.State.RELEASED) continue;
      if (advanced==REFERENCES_PER_ADVANCE) return progress;
      var proof=authority.queryRecovery(row,progress,ref);
      if (proof==null) throw new RunStartException("SAMPLE_CHECKPOINT_REFERENCE_MISSING",409);
      if ("ACTIVE".equals(proof.state())) proof=authority.releaseRecovery(row,progress,ref);
      if (!"RELEASED".equals(proof.state())) throw new RunStartException("SAMPLE_CHECKPOINT_RELEASE_INCOMPLETE",409);
      progress=store.recordSampleCheckpointReference(actor,row,ref.referenceId(),proof);
      advanced++;
    }
    return progress;
  }

  public SampleTermination.Report readSampleReport(String bearer,String space,String request,int limit) {
    return store.readSampleReport(resultReader(bearer,space),request,false,limit,sampleResults);
  }

  public SampleTermination.Report readScopedSampleReport(String bearer,String space,String operationId,int limit) {
    return store.readSampleReport(resultReader(bearer,space),operationId,true,limit,sampleResults);
  }

  public SampleTermination.Check checkSampleResult(String bearer,String space,String request,int limit,int source,int output,
      String field,String expected) {
    var reader=resultReader(bearer,space);
    // 数值比较也会产生可观察结果，先兑现字段授权再读取原数据。
    sampleResults.requireField(field);
    return store.checkSampleResult(reader,request,limit,source,output,field,expected);
  }

  StrictAsync.Captures debugStrictResults(String bearer,String space,String request,int limit) {
    return store.debugStrictResults(resultReader(bearer,space),request,limit,sampleResults);
  }

  private SampleResultPolicy.Reader resultReader(String bearer,String space) {
    if(!sampleResults.enabled()) throw new RunStartException("SAMPLE_RESULT_READ_DISABLED",403);
    return authority.authorizeSampleResults(bearer,space);
  }

  public SampleObservation.Progress readSampleObservation(String bearer, String space, String request) {
    return store.readSampleObservation(authority.authorize(bearer, space), request);
  }

  public SampleObservation.Progress readScopedSampleObservation(String bearer,String space,String operationId) {
    return store.readScopedSampleObservation(authority.authorizeObservation(bearer,space),operationId);
  }

  public SampleAttemptTelemetry.Observation readAttemptTelemetry(String bearer,String space,String request) {
    var row=store.find(authority.authorize(bearer,space),request);
    return telemetry==null ? SampleAttemptTelemetry.Observation.disabled() : telemetry.read(row.operationId());
  }

  Row cancelSettledDebug(Actor actor, Row row) {
    return settleAbort(actor,store.beginAbort(actor,row,"DEBUG_INPUT_CLOSED"));
  }

  private Row settleAbort(Actor actor, Row row) {
    if (row.phase() != Phase.ABORTING) return row;
    store.requireSampleSettled(actor,row);
    return releaseRunResources(actor,row) ? store.finishAbort(actor,row) : row;
  }

  private boolean releaseRunResources(Actor actor,Row row) {
    // 包引用由运行范围保护。必须先取得所有独立副本的关闭依据，再释放原范围引用。
    if (stageReplicas != null && !stageReplicas.closeBatch(actor, row, REFERENCES_PER_ADVANCE)) return false;
    var issued = store.worker(actor,row);
    if (issued!=null && !WorkerPreparation.Receipt.CLOSED.equals(issued.state())) {
      var client = requireWorker();
      var wire = workerWire(actor,row,issued,client.identity());
      store.recordWorkerClosed(actor,row,client.close(wire));
    }
    int advanced = 0;
    for (Reference reference : store.references(actor, row)) {
      if (reference.state() == ReferenceState.CLOSED) continue;
      if (advanced == REFERENCES_PER_ADVANCE) return false;
      // 关闭门覆盖取消前可能已经发出的获取请求，也覆盖尚未获取的预分配身份。
      authority.close(row, reference);
      row = store.recordClosed(actor, row, reference);
      advanced++;
    }
    return true;
  }

  private WorkerPreparation.Command workerWire(Actor actor,Row row,WorkerCommand issued,WorkerPreparation.IdentityProof target) {
    if (!issued.workerId().equals(target.workerId()) || !issued.sessionId().equals(target.sessionId())
        || !issued.sdkDigest().equals(target.sdkDigest())) throw new RunStartException("WORKER_SESSION_CHANGED",409);
    return issued.wire(row,store.references(actor,row));
  }

  private WorkerPreparationAuthority requireWorker() {
    if (worker==null) throw new RunStartException("WORKER_PREPARATION_DISABLED",503);
    return worker;
  }

  private void validateSample(ExecutionPlanCodec.Frozen frozen) {
    var plan = ExecutionPlanCodec.read(frozen);
    try {
      if (StrictAsyncPlan.uses(plan)) {
        if (!strictAsync || worker == null) throw new IllegalArgumentException("STRICT_ASYNC_RUNTIME_DISABLED");
        StrictAsyncPlan.verifyHost(plan,profile);
      } else if (SamplePlanAdmission.usesBoundedStageTime(plan)) {
        if (!timeExecution || !boundedStages) throw new IllegalArgumentException("BOUNDED_STAGE_TIME_RUNTIME_DISABLED");
        BoundedStagePlan.verifyHost(plan, profile);
      } else if (timeExecution && SamplePlanAdmission.usesStageExchangeTime(plan)) {
        SamplePlanAdmission.verifyStageExchangeTime(plan, profile);
      } else if (timeExecution && SamplePlanAdmission.usesPointTime(plan)) {
        SamplePlanAdmission.verifyTime(plan, profile);
      } else {
        SamplePlanAdmission.verify(plan, profile);
      }
    } catch (IllegalArgumentException denied) {
      throw new RunStartException(denied.getMessage(), 409);
    }
  }
}
