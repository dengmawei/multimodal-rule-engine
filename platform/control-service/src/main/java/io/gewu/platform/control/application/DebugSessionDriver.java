package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.application.DebugTimeDrain.Drain;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.persistence.DebugSessionMapper;
import io.gewu.platform.control.persistence.DebugSessionMapper.Session;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.DebugRun.*;
import io.gewu.platform.plan.ExecutionPlan.Role;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 持久夹具的有界驱动。每个会话有独立事务锁，实际接管、帧、R 和捕获沿正式控制协议提交。 */
public final class DebugSessionDriver {
  private final DebugSessionMapper db;
  private final DebugSessionMapper commandDb;
  private final io.gewu.platform.control.persistence.TimeRunObservationMapper timeHeads;
  private final TransactionTemplate serial;
  private final TransactionTemplate outside;
  private final RunStartCoordinator runs;
  private final RunPreparationAuthority auth;
  private final RunStartStore store;
  private final DebugTimeDrain timeDrain;
  private final long ttl;
  private final String retirementGroup;

  public DebugSessionDriver(org.mybatis.spring.SqlSessionTemplate sql, io.gewu.platform.control.config.DebugCommandDatabase commands, RunStartCoordinator runs,
      RunPreparationAuthority auth, RunStartStore store, long ttl, String retirementGroup) {
    if (ttl < 1000L || ttl > 86_400_000L) throw new IllegalArgumentException("DEBUG_SESSION_TTL_INVALID");
    this.ttl = ttl;
    this.retirementGroup = new Identity(retirementGroup).value();
    this.db = sql.getMapper(DebugSessionMapper.class);
    this.timeHeads = sql.getMapper(io.gewu.platform.control.persistence.TimeRunObservationMapper.class);
    this.commandDb = commands.commands;
    this.serial = commands.serial;
    this.serial.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.outside = new TransactionTemplate(serial.getTransactionManager());
    this.outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    this.runs = runs;
    this.auth = auth;
    this.store = store;
    this.timeDrain = new DebugTimeDrain(db,runs,store);
  }

  private static String json(Object object) { return WorkerPreparationCodec.write(object); }
  private static <T> T parse(String value, Class<T> type) {
    return WorkerPreparationCodec.read(value.getBytes(StandardCharsets.UTF_8), type);
  }
  private static Status status(Session row) {
    var state = parse(row.statusJson(), Status.class);
    var binding = parse(row.bindingJson(), DebugRun.Binding.class);
    if (!state.binding().equals(binding) || !binding.fixtureDigest().equals(row.fixtureDigest())
        || !binding.sessionId().equals(row.sessionId()) || !binding.spaceId().equals(row.spaceId())) {
      throw new RunStartException("DEBUG_SESSION_BINDING_MISMATCH",409);
    }
    return state;
  }
  private static String id() { return "dbg-" + UUID.randomUUID(); }
  private Session owned(Actor actor, String sessionId) { return owned(actor, db.find(sessionId)); }
  private Session owned(Actor actor, Session row) {
    if (row == null || !row.tenantId().equals(actor.tenantId()) || !row.orgId().equals(actor.orgId())
        || !row.spaceId().equals(actor.spaceId()) || !row.actorId().equals(actor.actorId())) {
      throw new RunStartException("DEBUG_SESSION_NOT_FOUND", 404);
    }
    return row;
  }

  public Status status(String bearer, String space, String sessionId) {
    return status(owned(auth.authorize(bearer, space), sessionId));
  }

  /** 服务间仅按完整原始绑定对账，返回无样本快照；这个入口没有发出运行命令的能力。 */
  public Status reconcile(String space, String sessionId, DebugRun.Binding binding) {
    if (!space.equals(binding.spaceId()) || !sessionId.equals(binding.sessionId())) throw new RunStartException("DEBUG_SESSION_NOT_FOUND",404);
    var session = db.find(sessionId);
    if (session == null) throw new RunStartException("DEBUG_SESSION_NOT_FOUND",404);
    var state = status(session);
    if (!binding.equals(state.binding())) throw new RunStartException("DEBUG_SESSION_NOT_FOUND",404);
    return state;
  }

  public Status command(String bearer, String space, String sessionId, DebugRun.Command command, boolean cancel) {
    var actor = auth.authorize(bearer, space);
    var bound = command.binding();
    if (!space.equals(bound.spaceId()) || !sessionId.equals(bound.sessionId())) {
      throw new RunStartException("DEBUG_SESSION_BINDING_MISMATCH", 409);
    }
    if (command.expectedVersion() == 0 && db.find(sessionId) == null) {
      var initial = new Status(bound, 0, 0, "CREATED", null, null, null, "NOT_ACQUIRED", command.fixture().initialClockMillis());
      serial.executeWithoutResult(tx -> {
        commandDb.ensureLock(sessionId);
        commandDb.create(new Session(sessionId, actor.tenantId(), actor.orgId(), space, actor.actorId(), id(), id(),
            bound.fixtureDigest(), json(bound), json(command.fixture()), json(initial), null, false));
        commandDb.deadline(sessionId, owned(actor, commandDb.find(sessionId)).requestId(), ttl,retirementGroup);
      });
    }
    var kind = cancel ? "CANCEL" : "ADVANCE";
    return serial.execute(tx -> {
      commandDb.lock(sessionId);
      var row = owned(actor,commandDb.find(sessionId));
      var before = status(row);
      if (!before.binding().equals(bound) || !row.fixtureJson().equals(json(command.fixture()))) {
        throw new RunStartException("DEBUG_SESSION_BINDING_MISMATCH", 409);
      }
      var receipt = commandDb.receipt(sessionId, command.commandId());
      if (receipt != null) {
        if (receipt.expectedVersion() != command.expectedVersion() || !receipt.commandKind().equals(kind)) {
          throw new RunStartException("DEBUG_COMMAND_CONFLICT", 409);
        }
        return parse(receipt.statusJson(), Status.class);
      }
      if (before.version() != command.expectedVersion()) throw new RunStartException("DEBUG_VERSION_STALE", 409);
      if (terminal(before)) return before;

      // 正式事务及失联后的恢复材料必须独立提交；会话命令锁只负责同一夹具的命令排序。
      Status after = outside.execute(ignore -> move(bearer, actor, row, before, command.fixture(), cancel));
      commandDb.update(sessionId, json(after));
      if (terminal(after) && "RELEASED".equals(after.releaseState())) commandDb.released(sessionId);
      commandDb.finish(sessionId, command.commandId(), command.expectedVersion(), kind, json(after));
      return after;
    });
  }

  private Status move(String bearer, Actor actor, Session session, Status before, DebugFixture fixture, boolean cancel) {
    if (terminal(before)) return before;
    var space = actor.spaceId();
    var request = session.requestId();
    var bound = before.binding();
    if (cancel || session.cancelRequested() || !Boolean.FALSE.equals(db.expired(session.sessionId()))) {
      db.cancel(session.sessionId());
      Row run;
      try { run = store.find(actor, request); }
      catch (RunStartException missing) {
        if (missing.status() != 404) throw missing;
        return progress(before, null, before.driverCursor(), "CANCELLED", null, "RELEASED", before.clockMillis());
      }
      return cancel(actor, session, before, run);
    }

    var run = runs.fresh(bearer, space, new RunStart.Command(request, session.taskId(), bound.graphId(),
        bound.graphRevision(), bound.planFingerprint()));
    if (before.operationId() == null) {
      return progress(before, run, before.driverCursor(), "PREPARING", "FRESH_ACCEPTED", "NOT_ACQUIRED", before.clockMillis());
    }
    if (run.phase() == Phase.COMPLETED) return done(before, run);
    if (run.phase() == Phase.ABORTED) return completedAbort(before, run, session.cancelRequested());
    if (run.phase() == Phase.ABORTING) return completedAbort(before, runs.cancel(bearer, space, request), false);
    var frozen = run.planPayload() == null
        ? auth.debugPlan(bearer, actor, run.command(), session.sessionId()) : run.spec().frozen();
    var plan = ExecutionPlanCodec.read(frozen);
    boolean strict = StrictAsyncPlan.uses(plan);
    boolean timed = InputProgress.usesPointTime(plan);
    requireSafePlan(plan, bound, strict);

    if (run.phase() == Phase.ACCEPTED || run.phase() == Phase.PREPARING) {
      if (run.planPayload() == null) store.fix(actor, run, Spec.from(run.command(), frozen));
      run = runs.prepare(bearer, space, request);
      return progress(before, run, before.driverCursor(), "PREPARING", "PACKAGE_REFERENCES", "HELD", before.clockMillis());
    }
    if (run.phase() == Phase.STOPPING || run.phase() == Phase.FINISHED_HELD) {
      if (!strict && !timed) return finishSample(bearer, before, run);
      return finished(before, runs.finishTime(bearer, space, request));
    }
    var gate = gate(actor, run);
    if (gate == null || "PREPARING".equals(gate.mode())) {
      if (strict) {
        store.bindDebugStrict(actor, run, fixture);
      } else if (timed) {
        var parts = fixture.partitions().stream().map(p -> new InputProgress.Partition(p, 1)).toList();
        boolean continuous = SamplePlanAdmission.usesContinuousTime(plan) || SamplePlanAdmission.usesStageExchangeTime(plan);
        runs.registerTimeInput(bearer, space, request, new InputProgress.RegistrationRequest(new Revision("1"), parts,
            InputProgress.bounded(plan) ? new InputProgress.AnalysisRange(fixture.rangeStartMillis(), fixture.rangeEndMillis()) : null,
            continuous ? new InputProgress.ContinuousPolicy(256, 4096) : null));
      }
      runs.prepareWorker(bearer, space, request);
      runs.armInitialUnits(bearer, space, request);
      if (strict) runs.activateStrict(bearer, space, request);
      else if (timed) runs.activateTime(bearer, space, request);
      else {
        var source = plan.nodes().stream().filter(n -> n.role() == Role.SOURCE).findFirst().orElseThrow();
        var ports = source.resolved().outputContracts().keySet();
        if (ports.size() != 1) throw new RunStartException("DEBUG_SAMPLE_SOURCE_PORT_REQUIRED", 409);
        var events = new io.gewu.platform.json.AppendEventJsonCodec();
        var records = fixture.steps().stream().filter(step -> step.kind() == DebugFixture.Kind.DATA)
            .map(step -> events.decode(step.event())).toList();
        if (records.isEmpty() || fixture.steps().stream().anyMatch(step -> step.kind() != DebugFixture.Kind.DATA
            && step.kind() != DebugFixture.Kind.INPUT_END)) throw new RunStartException("DEBUG_FINITE_SAMPLE_REQUIRED", 409);
        runs.stageSample(bearer, space, request, new SampleInput.Candidate(session.sessionId(), source.resolved().nodeId().value(),
            ports.iterator().next(), records));
        runs.registerSampleIngress(bearer, space, request);
        runs.activateSample(bearer, space, request);
      }
      return progress(before, run, before.driverCursor(), "RUNNING", "FIXTURE_READY", "HELD", before.clockMillis());
    }
    if ((timed || strict) && recoverIfChanged(actor,session,run,gate)) {
      return progress(before,run,before.driverCursor(),"RUNNING","RECOVERY", "HELD",before.clockMillis());
    }
    if (!"RUNNING".equals(gate.mode())) throw new RunStartException("DEBUG_GATE_NOT_RUNNING", 409);
    if (!timed && !strict) return sample(bearer, before, fixture, run);
    return strict ? strict(bearer, actor, session, before, fixture, run) : time(bearer, session, before, fixture, run, plan);
  }

  /** 只有固定 Worker 端点证明已换会话才启用新 owner。恢复意图、原栅栏与 R 后捕获可跨控制进程接续。 */
  private boolean recoverIfChanged(Actor actor, Session session, Row run, InitialRunAuthority.Gate gate) {
    var saved = db.receipt(session.sessionId(),"@recovery");
    var worker = runs.debugWorker();
    if (saved == null && gate.sessionId().equals(worker.sessionId())) return false;
    TimeRecovery.Reply reply = null;
    if (saved != null) {
      reply = runs.beginTimeRecovery(actor,run,new TimeRecovery.Request(saved.statusJson(),saved.expectedVersion()));
    }
    if (reply == null || !reply.sessionId().equals(worker.sessionId())) {
      String id = "debug-recover-" + gate.revision();
      db.recovery(session.sessionId(),gate.revision(),id);
      reply = runs.beginTimeRecovery(actor,run,new TimeRecovery.Request(id,gate.revision()));
    }
    if (reply.state() != TimeRecovery.State.ACTIVE) reply = runs.advanceTimeRecovery(actor,run,reply.recoveryId());
    if (reply.state() == TimeRecovery.State.BLOCKED) {
      throw new RunStartException(reply.failure()==null ? "DEBUG_RECOVERY_BASIS_UNAVAILABLE" : reply.failure(),409);
    }
    if (reply.state() == TimeRecovery.State.ACTIVE) {
      // 正式恢复按新 owner 提供原已确认帧的捕获责任；依赖尚在的 END 不阻塞其它 Unit 的恢复。
      if (!reply.pendingCaptures().isEmpty()) db.capturePending(session.sessionId());
      // 未确认的旧帧从正式 next 查回并以新权重新确认。已确认未捕获的则由上面的返回清单结算。
      db.confirm(session.sessionId(),null);
      db.completeRecovery(session.sessionId());
    }
    return true;
  }

  private InitialRunAuthority.Gate gate(Actor actor, Row run) {
    try { return store.readInitialAuthority(actor, run).gate(); }
    catch (RunStartException missing) {
      if (!missing.code().equals("INITIAL_AUTHORITY_NOT_FOUND")) throw missing;
      return null;
    }
  }

  private static void requireSafePlan(ExecutionPlan plan, DebugRun.Binding binding, boolean strict) {
    if (!plan.planFingerprint().value().equals(binding.planFingerprint())) throw new RunStartException("START_PLAN_CHANGED", 409);
    var sinks = plan.nodes().stream().filter(n -> n.role() == Role.SINK).toList();
    if (sinks.isEmpty() || sinks.stream().anyMatch(s -> !"sample-out".equals(s.connector().profile().value()))) {
      throw new RunStartException("DEBUG_CAPTURE_SINK_REQUIRED", 409);
    }

    if (binding.selectedNodeId() == null) return;
    var operators = plan.nodes().stream().filter(n -> n.role() == Role.OPERATOR).toList();
    var edges = new ArrayList<ExecutionPlan.EdgeSpec>();
    plan.stages().forEach(stage -> edges.addAll(stage.internalEdges()));
    plan.exchanges().forEach(exchange -> edges.add(exchange.edge()));
    var sources = plan.nodes().stream().filter(n -> n.role() == Role.SOURCE).toList();
    if (operators.size() != 1 || plan.nodes().size() != 3 || sources.size() != 1 || sinks.size() != 1
        || !operators.get(0).resolved().nodeId().value().equals(binding.selectedNodeId())) {
      throw new RunStartException("DEBUG_SINGLE_NODE_PLAN_REQUIRED", 409);
    }
    var source = sources.get(0).resolved().nodeId();
    var sink = sinks.get(0).resolved().nodeId();
    var selected = operators.get(0).resolved().nodeId();
    if (edges.stream().noneMatch(e -> e.from().nodeId().equals(source) && e.to().nodeId().equals(selected))
        || edges.stream().noneMatch(e -> e.from().nodeId().equals(selected) && e.to().nodeId().equals(sink))
        || edges.stream().anyMatch(e -> !(e.from().nodeId().equals(source) && e.to().nodeId().equals(selected)
           || e.from().nodeId().equals(selected) && e.to().nodeId().equals(sink)))) {
      throw new RunStartException("DEBUG_SINGLE_NODE_PLAN_REQUIRED",409);
    }
  }

  private Status sample(String bearer, Status before, DebugFixture fixture, Row run) {
    int cursor = before.driverCursor();
    if (cursor == fixture.steps().size()) return finishSample(bearer, before, run);
    var step = fixture.steps().get(cursor);
    if (step.kind() == DebugFixture.Kind.DATA) {
      int position = (int)fixture.steps().subList(0, cursor + 1).stream().filter(s -> s.kind() == DebugFixture.Kind.DATA).count();
      runs.admitSample(bearer, run.spaceId(), run.requestId(), position);
      var committed = runs.executeSample(bearer, run.spaceId(), run.requestId(), position);
      runs.confirmSample(bearer, run.spaceId(), run.requestId(), position, committed.workDigest());
      runs.captureSample(bearer, run.spaceId(), run.requestId(), position);
    }
    return progress(before, run, cursor + 1, "RUNNING", step.kind().name(), "HELD", before.clockMillis());
  }

  private Status finishSample(String bearer, Status before, Row run) {
    runs.beginSampleTermination(bearer, run.spaceId(), run.requestId(), SampleTermination.Reason.END);
    runs.advanceSampleTermination(bearer, run.spaceId(), run.requestId());
    return finished(before, runs.query(bearer, run.spaceId(), run.requestId()));
  }

  private Status time(String bearer, Session session, Status before, DebugFixture fixture, Row run, ExecutionPlan plan) {
    int index = before.driverCursor();
    var steps = fixture.steps();
    var space = run.spaceId();
    var request = run.requestId();
    if (index >= steps.size()) {
      var drain = timeDrain.drain(auth.authorize(bearer,space),session,run);
      if (drain != Drain.SETTLED) return waiting(before,run,drain);
      if (InputProgress.bounded(plan)) {
        if (!runs.readTimeInput(bearer, space, request).ended()) {
          return progress(before, run, index, "WAITING", "INPUT_END_REQUIRED", "HELD", before.clockMillis());
        }
        return finished(before, runs.finishTime(bearer, space, request));
      }
      // 持续图没有自然 END。固定样本排空后走真实关闭和引用释放，报告仍保留连续业务范围的限制。
      return completedAbort(before, runs.cancelSettledDebug(auth.authorize(bearer,space), run), false);
    }
    var step = steps.get(index);
    if (step.kind() == DebugFixture.Kind.RELEASE_MOCK_RESPONSE) throw new RunStartException("DEBUG_ASYNC_PROFILE_REQUIRED", 409);
    if (step.kind() == DebugFixture.Kind.ADVANCE_PROCESSING_TIME) {
      var drain = timeDrain.drain(auth.authorize(bearer,space),session,run);
      if (drain != Drain.SETTLED) return waiting(before,run,drain);
      return progress(before, run, index + 1, "RUNNING", "CLOCK_APPLIED", "HELD", step.millis());
    }

    var lane = runs.readTimeInput(bearer, space, request).lanes().stream()
        .filter(c -> c.sourcePartition().equals(step.partition())).findFirst().orElseThrow();
    long sequence = steps.subList(0, index + 1).stream().filter(s -> step.partition().equals(s.partition())).count();
    var position = new ExecutionRound.LanePosition(new Identity(step.partition()), 1, sequence, new Identity(lane.laneId()), sequence);
    var stamp = step.millis() == null ? null : new TimestampValue(Math.floorDiv(step.millis(), 1000),
        (int)Math.floorMod(step.millis(), 1000L) * 1_000_000);
    var input = new ExecutionRound.Input(ExecutionRound.Kind.valueOf(step.kind().name()), position,
        new Identity(step.id()), stamp, step.event());
    var receipt = runs.admitTimeInput(bearer, space, request, new InputProgress.Request(new Revision("1"), input));
    // 夹具游标记录步骤已持久接管，尚未结算的来源责任留在原 Lane。
    // 另一分片的 W/END 可能正是当前 Unit 发布和捕获所需的后继输入。
    timeDrain.drain(auth.authorize(bearer,space),session,run);
    return progress(before, run, index + 1, "RUNNING", "SETTLED".equals(receipt.state()) ? "SOURCE_SETTLED" : "SOURCE_ACCEPTED",
        "HELD", before.clockMillis());
  }

  private static Status waiting(Status before, Row run, Drain drain) {
    return drain == Drain.FRAME_BUDGET ? busy(before,run)
        : progress(before,run,before.driverCursor(),"WAITING","SOURCE_OR_CAPTURE_DEPENDENCY","HELD",before.clockMillis());
  }

  private Status strict(String bearer, Actor actor, Session session, Status before, DebugFixture fixture, Row run) {
    var space = run.spaceId();
    var request = run.requestId();
    int cursor = before.driverCursor();
    if (cursor == fixture.steps().size()) {
      if (!advancePending(bearer, run)) {
        return progress(before, run, cursor, "WAITING", "ASYNC_RESPONSE_OR_CLOCK", "HELD", before.clockMillis());
      }
      return finished(before, runs.finishTime(bearer, space, request));
    }

    var step = fixture.steps().get(cursor);
    Long clock = before.clockMillis();
    switch (step.kind()) {
      case DATA -> {
        runs.admitStrict(bearer, space, request, new StrictAsync.Input(step.id(), step.event()));
        advancePending(bearer, run);
      }
      case RELEASE_MOCK_RESPONSE -> {
        advancePending(bearer, run);
        try { store.releaseDebugMock(actor, run, step.id()); }
        catch (RunStartException pending) {
          if (!Set.of("DEBUG_ASYNC_START_PENDING","DEBUG_ASYNC_ATTEMPT_NOT_WAITING").contains(pending.code())) throw pending;
          return progress(before, run, cursor, "WAITING",pending.code(),"HELD",clock);
        }
        advancePending(bearer, run);
      }
      case ADVANCE_PROCESSING_TIME -> {
        advancePending(bearer, run);
        try { clock = store.advanceDebugClock(actor, run, step.id()); }
        catch (RunStartException pending) {
          if (!"DEBUG_CLOCK_FRONTIER_PENDING".equals(pending.code())) throw pending;
          return progress(before,run,cursor,"WAITING",pending.code(),"HELD",clock);
        }
        advancePending(bearer, run);
      }
      case WATERMARK -> {
        // WP14 按设备 Unit 归属发布 marker；同分片中已出现的各设备分别持有原 marker 身份。
        var devices = new TreeSet<String>();
        var codec = new io.gewu.platform.json.EventRecordJsonCodec();
        fixture.steps().subList(0, cursor).stream().filter(s -> s.kind() == DebugFixture.Kind.DATA
            && s.partition().equals(step.partition())).forEach(s -> {
              var value = codec.decode(s.event()).entityKey();
              if (!(value instanceof PublicValue.TextValue device)) throw new RunStartException("DEBUG_DEVICE_KEY_INVALID", 409);
              devices.add(device.value());
            });
        for (var device : devices) {
          runs.markStrict(bearer, space, request, new StrictAsync.Marker(markerId(step.id(), device), device, "WATERMARK", step.millis()));
        }
        advancePending(bearer, run);
      }
      case INPUT_END, INPUT_IDLE, INPUT_RESUME -> {
        // 严格异步没有来源 Lane 水位线协商，分片开闭约束由冻结夹具自身执行。
        advancePending(bearer, run);
      }
    }
    return progress(before, run, cursor + 1, "RUNNING", step.kind().name(), "HELD", clock);
  }

  private static String markerId(String step, String device) {
    return "dbgmark-" + SampleRound.hash(json(List.of(step,device))).substring(7);
  }

  private boolean advancePending(String bearer, Row run) {
    return advancePending(auth.authorize(bearer,run.spaceId()),run);
  }

  private boolean advancePending(Actor actor, Row run) {
    for (var delivery : store.pendingStrict(actor,run).deliveries()) {
      for (int attempt = 0; attempt < 8; attempt++) {
        var before = store.readStrict(actor,run,delivery);
        var after = runs.advanceStrict(actor,run,delivery);
        if (before.equals(after) || "PROTECTED_END".equals(after.phase()) || "MARK_PROTECTED".equals(after.phase())) break;
      }
    }
    return store.pendingStrict(actor,run).deliveries().isEmpty();
  }

  private Status cancel(Actor actor, Session session, Status before, Row run) {
    if (run.phase() == Phase.COMPLETED || run.phase() == Phase.ABORTED) {
      return progress(before, run, before.driverCursor(), "CANCELLED", null, "RELEASED", before.clockMillis());
    }
    if (run.phase() == Phase.STOPPING || run.phase() == Phase.FINISHED_HELD) {
      var plan = ExecutionPlanCodec.read(run.spec().frozen());
      if (!InputProgress.usesPointTime(plan) && !StrictAsyncPlan.uses(plan)) {
        runs.advanceSampleTermination(actor,run);
        run = store.find(actor,run.requestId());
        return progress(before, run, before.driverCursor(), run.phase() == Phase.COMPLETED ? "COMPLETED" : "CANCELLING",
            run.reason(), run.phase() == Phase.COMPLETED ? "RELEASED" : "HELD", before.clockMillis());
      }
      var closed = runs.finishTime(actor, run);
      return progress(before, closed, before.driverCursor(), closed.phase() == Phase.COMPLETED ? "CANCELLED" : "CANCELLING",
          closed.reason(), closed.phase() == Phase.COMPLETED ? "RELEASED" : "HELD", before.clockMillis());
    }
    if (run.planPayload() != null) {
      var plan = ExecutionPlanCodec.read(run.spec().frozen());
      boolean strict = StrictAsyncPlan.uses(plan);
      var gate = gate(actor, run);
      boolean timed = InputProgress.usesPointTime(plan);
      if (gate != null && (strict || timed) && Set.of("RUNNING","RECOVERING").contains(gate.mode())
          && recoverIfChanged(actor,session,run,gate)) {
        return progress(before,run,before.driverCursor(),"CANCELLING","RECOVERY","HELD",before.clockMillis());
      }
      if (gate != null && "RUNNING".equals(gate.mode())) {
        if (strict) {
          store.cancelDebugStrict(actor, run);
          if (!advancePending(actor, run)) {
            return progress(before, run, before.driverCursor(), "CANCELLING", "ASYNC_SETTLEMENT", "HELD", before.clockMillis());
          }
          // 已取消的异步工作取得原 R 后，沿正式终结路径关闭 Worker 与全部包引用。
          var closed = runs.finishTime(actor, run);
          return progress(before, closed, before.driverCursor(), closed.phase() == Phase.COMPLETED ? "CANCELLED" : "CANCELLING",
              closed.reason(), closed.phase() == Phase.COMPLETED ? "RELEASED" : "HELD", before.clockMillis());
        }
        if (!timed) {
          var accepted = store.readSampleIngress(actor, run).source().acceptedPosition();
          // 原输入持久接管后客户端可能先退出。只补已接管位置的帧/R/捕获。
          if (accepted > 0) {
            var frame = runs.executePosition(actor, run, accepted);
            store.confirmSampleFrame(actor, run, accepted, frame.workDigest());
            store.captureSample(actor, run, accepted);
          }
        }
        if (timed) {
          if (timeDrain.drain(actor, session, run) != Drain.SETTLED)
            return progress(before, run, before.driverCursor(), "CANCELLING", "INPUT_SETTLEMENT", "HELD", before.clockMillis());
          var closure = timeDrain.cancelSettled(actor,run,InputProgress.bounded(plan));
          boolean released = Set.of(Phase.COMPLETED,Phase.ABORTED).contains(closure.run().phase());
          String wait = closure.waitingFor() == null ? "PACKAGE_RELEASE" : closure.waitingFor();
          return progress(before, closure.run(), before.driverCursor(), released ? "CANCELLED" : "CANCELLING",
              released ? null : wait, released ? "RELEASED" : "HELD", before.clockMillis());
        }
      }
    }
    return completedAbort(before, runs.cancelSettledDebug(actor, run), true);
  }

  private static Status completedAbort(Status before, Row run, boolean cancelled) {
    boolean released = run.phase() == Phase.ABORTED;
    return progress(before, run, before.driverCursor(), released ? (cancelled ? "CANCELLED" : "COMPLETED")
        : (cancelled ? "CANCELLING" : "RUNNING"), released ? null : "PACKAGE_RELEASE", released ? "RELEASED" : "HELD", before.clockMillis());
  }
  private static Status finished(Status before, Row run) {
    return run.phase() == Phase.COMPLETED ? done(before, run)
        : progress(before, run, before.driverCursor(), "RUNNING", "PACKAGE_RELEASE", "HELD", before.clockMillis());
  }
  private static Status done(Status before, Row run) {
    return progress(before, run, before.driverCursor(), "COMPLETED", null, "RELEASED", before.clockMillis());
  }
  private static Status busy(Status before, Row run) {
    return progress(before, run, before.driverCursor(), "RUNNING", "FRAME_SETTLEMENT", "HELD", before.clockMillis());
  }
  private static Status progress(Status before, Row run, int cursor, String phase, String wait, String release, Long clock) {
    return new Status(before.binding(), Math.incrementExact(before.version()), cursor, phase,
        run == null ? null : run.operationId(), run == null ? null : run.runScope(), wait, release, clock);
  }
  private static boolean terminal(Status status) {
    return Set.of("COMPLETED", "CANCELLED").contains(status.phase());
  }

  /** 不保管用户令牌。服务端只对库钟已到期的不可变 owner/scope 收回执行权、结算已接纳工作并关闭原引用。 */
  public void retireExpired(String serviceActor) {
    for (var id : db.overdue(retirementGroup)) {
      db.defer(id);
      try {
        serial.executeWithoutResult(tx -> {
          commandDb.lock(id);
          var session = commandDb.find(id);
          if (session == null || !Boolean.TRUE.equals(commandDb.expired(id))) return;
          var before = status(session);
          if (terminal(before)) {
            if ("RELEASED".equals(before.releaseState())) commandDb.released(id);
            return;
          }
          var actor = new Actor(session.tenantId(),session.orgId(),session.spaceId(),session.actorId(),serviceActor,
              Math.addExact(System.currentTimeMillis(),60_000L));
          var after = outside.execute(ignore -> {
            db.cancel(id);
            Row run;
            try { run=store.find(actor,session.requestId()); }
            catch (RunStartException missing) {
              if (missing.status()!=404) throw missing;
              return progress(before,null,before.driverCursor(),"CANCELLED","SESSION_EXPIRED","RELEASED",before.clockMillis());
            }
            if (!run.taskId().equals(session.taskId()) || !run.serviceActor().equals(serviceActor)
                || before.runScope()!=null && !before.runScope().equals(run.runScope())) {
              throw new RunStartException("DEBUG_SESSION_BINDING_MISMATCH",409);
            }
            return cancel(actor,session,before,run);
          });
          commandDb.update(id,json(new Status(after.binding(),after.version(),after.driverCursor(),after.phase(),after.operationId(),
              after.runScope(),"SESSION_EXPIRED",after.releaseState(),after.clockMillis())));
          if (terminal(after) && "RELEASED".equals(after.releaseState())) commandDb.released(id);
        });
      } catch (RuntimeException unavailable) {
        org.slf4j.LoggerFactory.getLogger(DebugSessionDriver.class).warn("DEBUG_EXPIRED_SCOPE_RELEASE_PENDING session={}", id);
      }
    }
  }

  private Evidence evidence(Actor actor, Row run, ExecutionPlan plan) {
    var references = store.references(actor,run);
    int held = (int)references.stream().filter(r -> r.state() == ReferenceState.ACQUIRED).count();
    int released = (int)references.stream().filter(r -> r.state() == ReferenceState.CLOSED).count();
    if (plan == null || gate(actor,run) == null) return new Evidence(null,null,null,null,held,released);
    if (StrictAsyncPlan.uses(plan)) {
      var frames = db.asyncTotals(run.operationId());
      var timers = db.timerTotals(run.operationId());
      return new Evidence(frames.admitted(),frames.settled(),frames.committed()+timers.committed(),
          frames.committed()-frames.unconfirmed()+timers.confirmed(),held,released);
    }
    if (InputProgress.usesPointTime(plan)) {
      var lanes = store.readTimeInput(actor,run).lanes();
      var heads = timeHeads.totals(run.operationId());
      return new Evidence(lanes.stream().mapToLong(InputProgress.Cursor::admitted).sum(),
          lanes.stream().mapToLong(InputProgress.Cursor::settled).sum(), heads.committed(), heads.confirmed(), held,released);
    }
    var finite = store.readSampleObservation(actor,run.requestId());
    var confirmed = finite.recoveryConfirmedPosition();
    return new Evidence(finite.admittedPosition() == null ? null : finite.admittedPosition().longValue(),
        (long)finite.settledPositions(),null,confirmed == null ? null : confirmed.longValue(),held,released);
  }

  public Observation report(String bearer, String space, String sessionId) {
    var actor = auth.authorize(bearer, space);
    var session = owned(actor, sessionId);
    var state = status(session);
    // 即使没有输出也核对独立样本读取权限，禁止借报告入口推断其他用户的数据。
    auth.authorizeSampleResults(bearer, space);
    var fixture = parse(session.fixtureJson(), DebugFixture.class);
    if (!fixture.digest().value().equals(session.fixtureDigest())) throw new RunStartException("DEBUG_FIXTURE_CHANGED",409);
    if (state.operationId() == null) {
      return new Observation(state, state.phase(), "UNKNOWN", "PARTIAL", 0, false, List.of(), List.of("RUN_NOT_READY"));
    }
    var run = store.find(actor, session.requestId());
    if (!run.runScope().equals(state.runScope()) || !run.operationId().equals(state.operationId())) {
      throw new RunStartException("DEBUG_SESSION_BINDING_MISMATCH",409);
    }
    var plan = run.planPayload() == null ? null : ExecutionPlanCodec.read(run.spec().frozen());
    var facts = evidence(actor,run,plan);
    if (plan == null || "PREPARING".equals(state.phase()) || gate(actor,run) == null) {
      return new Observation(state, state.phase(), "UNKNOWN", "PARTIAL", 0, false, List.of(), List.of("RUN_NOT_READY"),facts);
    }
    var effects = new ArrayList<Effect>();
    long total;
    if (StrictAsyncPlan.uses(plan)) {
      var results = runs.debugStrictResults(bearer,space,run.requestId(),fixture.resultLimit());
      total = results.total();
      for (var visible : results.effects()) effects.add(effect(visible.eventPayload(),visible.effectId()));
    } else if (!InputProgress.usesPointTime(plan)) {
      var results = runs.readSampleReport(bearer, space, run.requestId(), fixture.resultLimit());
      total = results.totalEffects();
      for (var result : results.effects()) effects.add(effect(result.eventPayload(), result.effectId()));
    } else {
      var results = runs.readTimeResults(bearer, space, run.requestId(), fixture.resultLimit());
      total = results.totalEffects();
      for (var result : results.effects()) effects.add(effect(result.eventPayload(), result.effectId()));
    }

    boolean truncated = total > effects.size();
    var limits = new ArrayList<String>();
    if (truncated) limits.add("CAPTURE_DETAIL_TRUNCATED");
    boolean complete = "COMPLETED".equals(state.phase());
    if (!complete) limits.add("RUN_NOT_COMPLETED");
    boolean continuous = InputProgress.usesPointTime(plan) && !InputProgress.bounded(plan);
    if (continuous) limits.add("CONTINUOUS_FIXTURE_PREFIX");
    String business = business(effects, complete, continuous, truncated);
    if (business.equals("UNKNOWN")) limits.add("BUSINESS_COVERAGE_UNPROVEN");
    return new Observation(state, state.phase(), business,
        complete && !truncated ? "COMPLETE" : "PARTIAL", total, truncated, effects, limits,facts);
  }

  /** 质量与覆盖来自授权输出。排空或关闭只能证明计算完成，缺字段、详情截断及无样本保留未知。 */
  static String business(List<Effect> effects, boolean finished, boolean continuous, boolean truncated) {
    if (continuous) return "PARTIAL";
    boolean proven = !effects.isEmpty();
    for (var effect : effects) {
      var json = io.gewu.platform.control.client.ControlJson.read(effect.eventPayload().getBytes(StandardCharsets.UTF_8),
          tools.jackson.databind.JsonNode.class);
      var value = json.path("value");
      var fields = value.path("payload").path("data").path("values");
      var coverage = fields.path("completeness").path("data").path("value").asText("");
      var unknown = fields.path("unknownMillis").path("data").path("value").asText("");
      var condition = fields.path("condition").path("data").path("value").asText("");
      if ("UNKNOWN".equals(condition) || unknown.matches("[1-9][0-9]*") || "PARTIAL".equals(coverage)) return "PARTIAL";
      var flags = value.path("quality").path("flags");
      boolean good = false;
      if (flags.isArray()) for (var flag : flags) {
        if (flag.asText().equals("GOOD")) good = true;
        else if (Set.of("PARTIAL", "PARTIAL_TIME_RANGE", "BAD", "MISSING", "UNKNOWN", "STALE").contains(flag.asText())) return "PARTIAL";
        else good = false;
      }
      String kind = value.path("recordKind").asText("");
      if (kind.equals("periodModeReport") || kind.equals("periodQuantityReport")) {
        proven &= (coverage.equals("GOOD") || coverage.equals("COMPLETE")) && unknown.equals("0");
      } else proven &= good && !kind.isEmpty();
    }
    return finished && !truncated && proven ? "COMPLETE" : "UNKNOWN";
  }

  private static Effect effect(String payload, String identity) {
    var json = io.gewu.platform.control.client.ControlJson.read(payload.getBytes(StandardCharsets.UTF_8), tools.jackson.databind.JsonNode.class);
    var trace = json.path("trace");
    return new Effect(identity, text(trace, "nodeId"), text(trace, "trigger"), payload);
  }
  private static String text(tools.jackson.databind.JsonNode json, String key) {
    var value = json.path(key);
    return value.isString() ? value.asString() : null;
  }
}
