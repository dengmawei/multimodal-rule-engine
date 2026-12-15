package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.StrictAsyncWork.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

/** 调用者持原运行行锁。网络在两个短事务之间执行，R、租约和完成通道只信任数据库的决定。 */
final class MyBatisStrictAsync {
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();
  private final RunStartMapper runs;
  private final StrictAsyncMapper operations;
  private final StrictAsyncTimerMapper timers;
  private final StrictAsyncDispatchMapper dispatch;
  private final String dispatchGroup;
  private final StrictAsync.Limits limits;

  MyBatisStrictAsync(RunStartMapper runs, StrictAsyncMapper operations, StrictAsyncTimerMapper timers, StrictAsync.Limits limits,
      StrictAsyncDispatchMapper dispatch,String dispatchGroup) {
    this.runs = runs;
    this.operations = operations;
    this.timers = timers;
    this.dispatch=dispatch;
    this.dispatchGroup=dispatchGroup;
    this.limits = limits;
  }

  Snapshot activate(Row run) {
    route(run);
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null) openDebug(run,debug);
    var gate = runs.gate(run);
    if (run.phase() != Phase.PREPARED || gate == null) throw conflict("STRICT_ASYNC_GATE_REQUIRED");
    if (Gate.PREPARING.equals(gate.mode())) changed(runs.openSampleGate(gate));
    else if (!Gate.RUNNING.equals(gate.mode())) throw conflict("STRICT_ASYNC_GATE_REQUIRED");
    return new Snapshot(runs.gate(run),runs.assignments(run));
  }

  StrictAsync.View admit(Row run, StrictAsync.Input input, Function<InitialUnitPreparation.Unit,Assignment> assign) {
    var route = route(run);
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null && !debug.step(input.deliveryId(),DebugFixture.Kind.DATA).event().equals(input.event()))
      throw conflict("DEBUG_FIXTURE_CHANGED");
    var previous = operations.find(run.operationId(),input.deliveryId());
    if (previous != null) {
      if (previous.phase().startsWith("MARK_") || !previous.inputPayload().equals(input.event())) throw conflict("STRICT_ASYNC_DELIVERY_CHANGED");
      return view(run,previous);
    }
    var event = EVENTS.decode(input.event());
    EVENTS.requireContract(event,route.input().edge().contract());
    if (input.event().getBytes(StandardCharsets.UTF_8).length > StrictAsyncWork.VALUE_BYTES)
      throw conflict("STRICT_ASYNC_INPUT_LIMIT");

    return enqueue(run,input.deliveryId(),input.event(),event.entityKey(),null,assign);
  }

  StrictAsync.View marker(Row run,StrictAsync.Marker marker,Function<InitialUnitPreparation.Unit,Assignment> assign) {
    var payload=WorkerPreparationCodec.write(marker);
    var prior=operations.find(run.operationId(),marker.deliveryId());
    if (prior!=null) {
      if (!prior.phase().startsWith("MARK_") || !prior.inputPayload().equals(payload)) throw conflict("STRICT_ASYNC_DELIVERY_CHANGED");
      return view(run,prior);
    }
    return enqueue(run,marker.deliveryId(),payload,new io.gewu.platform.contracts.PublicValue.TextValue(marker.deviceId()),marker,assign);
  }

  private StrictAsync.View enqueue(Row run,String delivery,String payload,io.gewu.platform.contracts.PublicValue key,
      StrictAsync.Marker marker,Function<InitialUnitPreparation.Unit,Assignment> assign) {
    var gate = active(run);
    var route = route(run);
    if (operations.count(run.operationId()) >= limits.retainedInputs()) throw conflict("STRICT_ASYNC_INPUT_LIMIT");
    // 从实际输入的业务键确定 Unit，调用方不能提交任意 Unit 或自行推进输入序号。
    String domain = route.stage().demands().partition().keyDomain().value();
    String stage = route.stage().stageId().value();
    var unit = InitialUnitPreparation.Unit.keyed(run.runScope(),run.runId(),stage,"OPERATOR",gate.workerId(),
        gate.sessionId(),domain,SampleState.key(domain,key));
    if (runs.assignments(run).stream().noneMatch(a -> a.unitId().equals(unit.unitId()))) assign.apply(unit);
    var last = operations.latest(run.operationId(),stage,unit.unitId());
    if (marker!=null) {
      var prior=operations.latestMarker(run.operationId(),stage,unit.unitId(),marker.kind());
      if (prior!=null && decode(prior.inputPayload(),StrictAsync.Marker.class).position()>marker.position())
        throw conflict("STRICT_ASYNC_MARKER_BACKWARDS");
    }
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null) openDebug(run,debug);
    long now = businessMillis(debug);
    changed(operations.admit(Map.of("operation",run.operationId(),"delivery",delivery,
        "unit",unit.unitId(),"stage",stage,"sequence",last == null ? 1 : last.inputSeq()+1,
        "event",payload,"now",now,"deadline",Math.addExact(now,limits.timeoutMillis()),
        "maxAttempts",limits.maxAttempts(),"initialPhase",marker==null ? "ADMITTED" : "MARK_WAIT")));
    if (dispatch!=null) {
      // 所有者已通过原请求授权。持久票据仅委托这个服务在原 scope 下完成这条责任，不保存用户凭据。
      changed(dispatch.insert(new StrictAsync.Ticket(run.operationId(),delivery,run.runScope(),run.tenantId(),run.orgId(),
          run.spaceId(),run.serviceActor(),dispatchGroup)));
    }
    return read(run,delivery);
  }

  StrictAsync.View read(Row run,String delivery) { return view(run,entry(run,delivery)); }

  UnitMigration.StrictBasis migrationBasis(Row run, Assignment owner) {
    var head = operations.head(run.operationId(), owner.stageId(), owner.unitId());
    var fired = timers.lastFrame(run.operationId(), owner.unitId());
    var active = timers.active(run.operationId(), owner.unitId());
    var evidence = new ArrayList<Object>();
    evidence.addAll(List.of(run.runScope(), run.runSpecFingerprint(), owner.stageId(), owner.unitId(), owner.ownerEpoch()));
    long stateSeq = 0;
    long inputPosition = 0;
    if (head != null) {
      if (Set.of("STARTED", "RESULT_COMMITTED", "ENDED", "MARK_COMMITTED").contains(head.phase())) {
        throw conflict("UNIT_MIGRATION_FRONTIER_NOT_SETTLED");
      }
      if ("MARK_PROTECTED".equals(head.phase())) {
        var marker = control(head);
        stateSeq = marker.stateSeq();
      } else {
        var source = start(run, head);
        stateSeq = source.stateSeq();
        if (head.outcomePayload() != null) stateSeq = result(head).stateSeq();
        if (head.endPayload() != null) stateSeq = end(head).stateSeq();
      }
      inputPosition = head.inputSeq();
      evidence.add(head);
    }
    if (fired != null) {
      if (!"CONFIRMED".equals(fired.phase())) throw conflict("UNIT_MIGRATION_FRONTIER_NOT_SETTLED");
      var frame = timerFrame(fired);
      stateSeq = Math.max(stateSeq, frame.stateSeq());
      evidence.add(fired);
    }
    for (var current : active) {
      var original = start(run, entry(run, current.registrationDelivery()));
      var captured = timer(current);
      if (original.timerChanges().stream().noneMatch(change ->
          change.action() == ExecutionFrame.TimerAction.REGISTER && captured.equals(change.timer()))) {
        throw conflict("STRICT_ASYNC_RECOVERY_TIMER_MISMATCH");
      }
    }
    evidence.add(active);
    // 新接管的 ADMITTED 条目仍在原 Unit 序列中。它们不改变已确认切点或已外发尝试身份。
    return new UnitMigration.StrictBasis(inputPosition, stateSeq,
        new io.gewu.platform.contracts.PackageDigest(SampleRound.hash(WorkerPreparationCodec.write(evidence))));
  }

  void bindDebug(Row run,DebugFixture fixture) {
    route(run);
    DebugStrictScope.bind(operations,run,fixture);
  }
  private DebugStrictScope debug(Row run) {
    var debug=DebugStrictScope.load(operations,run);
    if (debug==null) throw conflict("DEBUG_SCOPE_REQUIRED");
    return debug;
  }
  private long businessMillis(DebugStrictScope debug) {
    return debug!=null && debug.state.clockMillis()!=null ? debug.state.clockMillis() : runs.sampleCommitMillis();
  }
  private boolean expired(Row run) { return !Boolean.FALSE.equals(runs.debugExpired(run.requestId())); }
  private void openDebug(Row run,DebugStrictScope debug) {
    debug.open();
    if (expired(run)) throw conflict("DEBUG_SESSION_EXPIRED");
  }
  long advanceClock(Row run,String stepId) {
    var debug=debug(run);
    var step=debug.step(stepId,DebugFixture.Kind.ADVANCE_PROCESSING_TIME);
    var replay=debug.receipt(stepId);
    if (replay!=null) return replay.observedMillis();
    openDebug(run,debug);
    active(run);
    Long old=debug.state.clockMillis();
    if (old==null || step.millis()<old || operations.unobserved(run.operationId())!=0)
      throw conflict("DEBUG_CLOCK_FRONTIER_PENDING");

    var basis=new ArrayList<String>();
    for (var prior : debug.fixture.steps()) {
      if (prior.id().equals(stepId)) break;
      if (prior.kind()==DebugFixture.Kind.DATA) {
        var row=operations.find(run.operationId(),prior.id());
        if (row==null || row.startDigest()==null) throw conflict("DEBUG_CLOCK_FRONTIER_PENDING");
        basis.add(start(run,row).digest());
      } else if (prior.kind()==DebugFixture.Kind.RELEASE_MOCK_RESPONSE) {
        var row=operations.find(run.operationId(),prior.afterData());
        if (debug.receipt(prior.id())==null || !protectedInput(row)) throw conflict("DEBUG_CLOCK_FRONTIER_PENDING");
        basis.add(end(row).digest());
      } else if (prior.kind()==DebugFixture.Kind.ADVANCE_PROCESSING_TIME && debug.receipt(prior.id())==null)
        throw conflict("DEBUG_CLOCK_FRONTIER_PENDING");
    }
    debug.apply(new DebugStrictScope.Receipt(stepId,step.afterData(),SampleRound.hash(WorkerPreparationCodec.write(basis)),
        old,step.millis()),step.millis());
    return step.millis();
  }
  StrictAsync.View releaseMock(Row run,String stepId) {
    var debug=debug(run);
    openDebug(run,debug);
    active(run);
    var step=debug.step(stepId,DebugFixture.Kind.RELEASE_MOCK_RESPONSE);
    var row=operations.find(run.operationId(),step.afterData());
    if (row==null || row.startDigest()==null) throw conflict("DEBUG_ASYNC_START_PENDING");
    if (debug.receipt(stepId)!=null) return view(run,row);
    if (!"IN_FLIGHT".equals(row.phase())) {
      if ("READY".equals(row.phase()) || "STARTED".equals(row.phase())) throw conflict("DEBUG_ASYNC_ATTEMPT_NOT_WAITING");
      throw conflict("DEBUG_ASYNC_RELEASE_STALE");
    }
    long now=businessMillis(debug);
    if (now>=row.expiresMillis() || debug.released(row.deliveryId())!=null) throw conflict("DEBUG_ASYNC_RELEASE_STALE");
    debug.apply(new DebugStrictScope.Receipt(stepId,row.deliveryId(),start(run,row).digest(),
        debug.state.clockMillis(),now),debug.state.clockMillis());
    return view(run,row);
  }
  void cancelDebug(Row run) {
    var debug=debug(run);
    debug.cancel();
    retireCancelledTimers(run);
  }
  private void retireCancelledTimers(Row run) {
    // 已发的开始帧仍可携带登记/替换定时器的决定。所有输入结算后才注销余下活动代次。
    if (operations.unsettled(run.operationId())==0) timers.retireCancelled(run.operationId());
  }

  StrictAsync.PendingPage pending(Row run) {
    // 本批每个 scope 的保管总量有明确上限。进程重启可以只读发现待结算交付，无须保留外部调用者缓存。
    return new StrictAsync.PendingPage(operations.pending(run.operationId()));
  }

  StrictAsync.Results results(Row run,String delivery) {
    var e = entry(run,delivery);
    if (e.phase().startsWith("MARK_")) {
      var effects=timers.effects(run.operationId(),e.unitId(),delivery).stream()
          .map(MyBatisStrictAsync::timerFrame).flatMap(f->f.events().stream()).toList();
      if (effects.isEmpty() && !"MARK_PROTECTED".equals(e.phase())) throw conflict("STRICT_ASYNC_OUTPUT_NOT_CONFIRMED");
      return new StrictAsync.Results(run.runScope(),delivery,"MARK_PROTECTED".equals(e.phase()) ? control(e).digest() : null,effects);
    }
    if (!"PROTECTED_END".equals(e.phase())) throw conflict("STRICT_ASYNC_OUTPUT_NOT_CONFIRMED");
    var end = end(e);
    return new StrictAsync.Results(run.runScope(),e.requestId(),end.digest(),end.events());
  }

  /** 持原运行锁分页复核 R 后效果；每页八条。明细额度只限制返回量，总数及帧校验覆盖完整保管范围。 */
  StrictAsync.Captures debugCaptures(Row run,int limit,SampleResultPolicy policy) {
    if (!RunStart.isDebugIdentity(run.requestId()) || limit < 1 || limit > 100) throw conflict("DEBUG_CAPTURE_SCOPE_INVALID");
    var capture = new DebugCaptureProjection(run.runScope(),limit,policy);
    for (int offset=0;;offset+=8) {
      var page=operations.page(run.operationId(),offset);
      for (var entry : page) {
        if ("PROTECTED_END".equals(entry.phase())) {
          start(run,entry);
          capture.add(entry.deliveryId(),end(entry).events());
        } else if ("MARK_PROTECTED".equals(entry.phase())) control(entry);
      }
      if (page.size()<8) break;
    }
    for (int offset=0;;offset+=8) {
      var page=timers.protectedDebugPage(run.operationId(),offset);
      for (var slot : page) capture.add(slot.markerDelivery(),timerFrame(slot).events());
      if (page.size()<8) break;
    }
    return capture.results();
  }

  StrictAsync.Step next(Row run,String delivery) {
    return next(run,delivery,true);
  }
  StrictAsync.Step next(Row run,String delivery,boolean attemptCapacity) {
    var e = entry(run,delivery);
    var view = view(run,e);
    if (protectedInput(e)) return new StrictAsync.Step(view,null,null,null);
    var gate = active(run);
    var owner = runs.unitAssignment(run, e.unitId());
    if (owner != null && Assignment.REVOKED.equals(owner.state())) {
      // 输入接纳与旧执行权分开。冻结期间不重新领取尝试，也不为该 Unit 派发完成回调。
      return new StrictAsync.Step(view, null, null, null);
    }
    var target = target(run, e, gate, owner);
    String worker = target.sessionId().equals(gate.sessionId()) ? null : owner.workerId();
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null && !debug.state.cancelling() && expired(run)) {
      // 回收由真实期限触发，独立于冻结的业务钟。调度器可在原票据上接续取消与完成。
      debug.cancel();
      debug=debug(run);
    }
    long now=businessMillis(debug);
    var p = keys(e);
    p.put("now",now);
    switch (e.phase()) {
      case "ADMITTED","MARK_WAIT" -> {
        var last = operations.previous(run.operationId(),e.stageId(),e.unitId(),e.inputSeq());
        if (e.inputSeq() != 1 && !protectedInput(last))
          return new StrictAsync.Step(view,null,null,null);
        var prior = basis(last);
        if ("ADMITTED".equals(e.phase())) {
          var work = new Start(target,e.deliveryId(),e.inputSeq(),prior.seq(),prior.digest(),e.inputPayload(),
              e.admittedMillis(),e.deadlineMillis(),e.maxAttempts(),prior.state(),
              timers.active(run.operationId(),e.unitId()).stream().map(MyBatisStrictAsync::timer).toList(),
              debug==null ? null : debug.state.fixtureDigest());
          return new StrictAsync.Step(view,work,null,null,null,worker);
        }
        var marker=decode(e.inputPayload(),StrictAsync.Marker.class);
        if ("WATERMARK".equals(marker.kind())) {
          var fired=timers.latest(run.operationId(),e.unitId(),delivery);
          if (fired!=null) {
            var frame=timerFrame(fired);
            if ("CONSUMED".equals(fired.phase())) {
              changed(timers.confirm(fired));
              return new StrictAsync.Step(read(run,delivery),null,null,null);
            }
            prior=new Basis(frame.stateSeq(),frame.digest(),frame.state());
          }
          var due=due(run,e,marker);
          if (due!=null) {
            var work=new TimerWork(target,start(run,entry(run,due.registrationDelivery())),timer(due),
                marker.position(),prior.seq(),prior.digest(),prior.state(),debug==null ? null : e.admittedMillis());
            return new StrictAsync.Step(view,null,null,null,work,worker);
          }
        }
        var control=new StrictAsync.ControlFrame(marker,run.runScope(),e.stageId(),e.unitId(),e.inputSeq(),
            prior.seq()+1,prior.digest(),prior.state());
        p.putAll(Map.of("end",WorkerPreparationCodec.write(control),"endDigest",hex(control.digest())));
        changed(operations.mark(p));
      }
      case "MARK_COMMITTED" -> { control(e); changed(operations.protectMarker(p)); }
      case "STARTED" -> { start(run,e); changed(operations.protectStart(p)); }
      case "READY" -> {
        var frame = start(run,e);
        var id = UUID.randomUUID().toString();
        if (now >= e.deadlineMillis()) {
          var timeout = timeout(e,target);
          p.put("outcome",proof(frame,timeout,debug==null ? null : now));
          changed(operations.expireReady(p));
        } else if (attemptCapacity || debug!=null) {
          long expires = debug==null ? Math.min(Math.addExact(now,limits.attemptMillis()),e.deadlineMillis()) : e.deadlineMillis();
          p.putAll(Map.of("attempt",id,"generation",e.attemptNo()+1,"session",target.sessionId(),
              "branch",target.branchId(),"epoch",target.ownerEpoch(),"expires",expires));
          changed(operations.reserve(p));
          if (debug==null)
            return new StrictAsync.Step(read(run,delivery),null,
                new Attempt(target,frame,frame.stateSeq(),id,e.attemptNo()+1,expires),null,null,worker);
        }
      }
      case "IN_FLIGHT" -> {
        if (debug!=null && debug.state.cancelling()) {
          attemptIdentity(p,e);
          var cancelled=new Outcome(e.requestId(),e.attemptId(),e.sessionId(),e.branchId(),e.ownerEpoch(),"CANCELLED",null);
          p.put("outcome",proof(start(run,e),cancelled,now));
          changed(operations.cancelResult(p));
        } else if (now >= e.expiresMillis()) {
          attemptIdentity(p,e);
          if (now < e.deadlineMillis() && e.attemptNo() < e.maxAttempts()) changed(operations.retry(p));
          else {
            p.put("outcome",proof(start(run,e),timeout(e,target),debug==null ? null : now));
            changed(operations.timeout(p));
          }
        } else if (debug!=null && attemptCapacity) {
          if (!target.sessionId().equals(e.sessionId()) || !target.branchId().equals(e.branchId()) || target.ownerEpoch()!=e.ownerEpoch()) {
            attemptIdentity(p,e);
            p.putAll(Map.of("newAttempt",UUID.randomUUID().toString(),"newSession",target.sessionId(),"newBranch",target.branchId(),
                "newEpoch",target.ownerEpoch()));
            changed(operations.rebindDebugAttempt(p));
          } else {
            var released=debug.released(delivery);
            if (released!=null) {
              var frame=start(run,e);
              return new StrictAsync.Step(view,null,
                  new Attempt(target,frame,frame.stateSeq(),e.attemptId(),e.attemptNo(),e.expiresMillis(),released),
                  null,null,worker);
            }
          }
        }
      }
      case "RESULT_COMMITTED" -> {
        result(e);
        p.put("outcome",e.outcomePayload());
        changed(operations.protectResult(p));
      }
      case "RECEIVED" -> {
        var frame = start(run,e);
        var receipt=result(e);
        var original=receipt.original();
        // 已收件的结果是持久业务责任，新 owner 只重绑本地完成投递信封，保留原尝试证明。
        var bound = new Outcome(original.requestId(),original.attemptId(),target.sessionId(),target.branchId(),
            target.ownerEpoch(),original.status(),original.result());
        return new StrictAsync.Step(view,null,null,new Complete(target,frame,bound,receipt.stateSeq(),receipt.digest(),receipt),
            null,worker);
      }
      case "ENDED" -> { end(e); changed(operations.protectEnd(p)); }
      default -> throw conflict("STRICT_ASYNC_PHASE_INVALID");
    }
    if (debug!=null && debug.state.cancelling()) retireCancelledTimers(run);
    return new StrictAsync.Step(read(run,delivery),null,null,null);
  }

  StrictAsync.View commitStart(Row run,Start work,StartFrame frame) {
    var e = entry(run,work.deliveryId());
    requireTarget(run,e,work.target());
    var route = route(run);
    var node = ExecutionPlanCodec.read(run.spec().frozen()).nodes().stream()
        .filter(n -> n.role() == ExecutionPlan.Role.OPERATOR).findFirst().orElseThrow().resolved();
    if (!frame.scope().equals(run.runScope()) || !frame.stageId().equals(e.stageId()) || !frame.unitId().equals(e.unitId())
        || !frame.packageDigest().equals(node.packageDigest().value()) || !frame.nodeId().equals(route.stage().nodeIds().get(0).value())
        || !frame.deliveryId().equals(e.deliveryId()) || frame.inputSeq() != e.inputSeq()
        || frame.stateSeq() != work.previousStateSeq()+1 || !frame.previousFrameDigest().equals(work.previousFrameDigest())
        || !frame.event().equals(e.inputPayload()) || frame.observedMillis() != e.admittedMillis()
        || frame.deadlineMillis() != e.deadlineMillis() || frame.maxAttempts() != e.maxAttempts()
        || !Objects.equals(frame.debugFixtureDigest(),work.debugFixtureDigest())
        || !frame.planPayloadDigest().equals(run.planPayloadDigest()) || !frame.operationId().equals(StrictAsyncPlan.PROVIDER.value()))
      throw conflict("STRICT_ASYNC_START_CHANGED");
    var p = keys(e);
    p.putAll(Map.of("start",WorkerPreparationCodec.write(frame),"digest",hex(frame.digest()),"request",frame.requestId()));
    if (e.startDigest() == null) {
      changed(operations.start(p));
      registerTimers(run,e,frame);
    }
    else if (!e.startDigest().equals(hex(frame.digest()))) throw conflict("STRICT_ASYNC_START_CHANGED");
    return read(run,e.deliveryId());
  }

  StrictAsync.View receive(Row run,Attempt work,Outcome output) {
    var e = entry(run,work.frame().deliveryId());
    requireTarget(run,e,work.target());
    if (!work.frame().requestId().equals(output.requestId()) || !work.attemptId().equals(output.attemptId())
        || !work.target().sessionId().equals(output.sessionId()) || !work.target().branchId().equals(output.branchId())
        || work.target().ownerEpoch() != output.ownerEpoch() || !work.attemptId().equals(e.attemptId()))
      throw conflict("STRICT_ASYNC_ATTEMPT_STALE");
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null && (debug.state.cancelling() || expired(run) || work.debugRead()==null
        || !work.debugRead().equals(debug.released(e.deliveryId())))) throw conflict("STRICT_ASYNC_ATTEMPT_STALE");
    if (!"IN_FLIGHT".equals(e.phase())) {
      if (e.outcomePayload()!=null && result(e).original().equals(output)) return view(run,e);
      throw conflict("STRICT_ASYNC_ATTEMPT_STALE");
    }
    // 无法判定的调用保留在途租约，由库钟到期后重试或终结；不能把未知当有效查询结果。
    if ("UNKNOWN".equals(output.status())) return view(run,e);
    var p = keys(e);
    attemptIdentity(p,e);
    long now=businessMillis(debug);
    p.putAll(Map.of("now",now,"outcome",proof(work.frame(),output,debug==null ? null : now),"status",output.status()));
    if ("TIMEOUT".equals(output.status()) && e.attemptNo()<e.maxAttempts() && now<e.deadlineMillis()) {
      // 只读执行器可提前报告物理超时。单独失效当前代次，下一次调度重新从受 R 保护的意图领取。
      changed(now<e.expiresMillis() ? operations.retryPhysicalTimeout(p) : operations.retry(p));
    } else changed(operations.receive(p));
    return read(run,e.deliveryId());
  }

  StrictAsync.View commitEnd(Row run,Complete work,EndFrame frame) {
    var e = entry(run,work.frame().deliveryId());
    requireTarget(run,e,work.target());
    if (!frame.requestId().equals(e.requestId()) || !frame.startFrameDigest().equals(work.frame().digest())
        || !result(e).digest().equals(frame.outcomeFrameDigest()) || frame.stateSeq() != work.confirmedStateSeq()+1
        || frame.settledCursor() != e.inputSeq())
      throw conflict("STRICT_ASYNC_END_CHANGED");
    var contract = route(run).output().edge().contract();
    frame.events().forEach(event -> EVENTS.requireContract(EVENTS.decode(event),contract));
    var p = keys(e);
    p.putAll(Map.of("request",e.requestId(),"end",WorkerPreparationCodec.write(frame),"endDigest",hex(frame.digest())));
    if (e.endDigest() == null) changed(operations.finish(p));
    else if (!e.endDigest().equals(hex(frame.digest()))) throw conflict("STRICT_ASYNC_END_CHANGED");
    return read(run,e.deliveryId());
  }

  private void registerTimers(Row run,StrictAsyncMapper.Entry e,StartFrame frame) {
    if (frame.timerChanges().isEmpty()) return;
    var active=new HashMap<String,StrictAsyncTimerMapper.Slot>();
    timers.active(run.operationId(),e.unitId()).forEach(t -> active.put(t.timerName(),t));
    for (var change : frame.timerChanges()) {
      var t=change.timer();
      var old=active.remove(t.timerName().value());
      if (change.action()==ExecutionFrame.TimerAction.CANCEL && (old==null || !timer(old).equals(t)))
        throw conflict("STRICT_ASYNC_TIMER_CHANGED");
      if (old!=null) changed(timers.retire(old));
      if (change.action()==ExecutionFrame.TimerAction.REGISTER) {
        var slot=new StrictAsyncTimerMapper.Slot(run.operationId(),e.unitId(),t.timerName().value(),t.generation(),
            e.deliveryId(),t.dueTime().instant().toEpochMilli(),WorkerPreparationCodec.write(t),"ACTIVE",null,null,null,null);
        changed(timers.insert(slot));
        active.put(slot.timerName(),slot);
      }
    }
    if (active.size()>16) throw conflict("STRICT_ASYNC_TIMER_LIMIT");
  }

  private StrictAsyncTimerMapper.Slot due(Row run,StrictAsyncMapper.Entry e,StrictAsync.Marker marker) {
    return timers.active(run.operationId(),e.unitId()).stream().filter(t->t.dueMillis()<=marker.position()).findFirst().orElse(null);
  }

  StrictAsync.View commitTimer(Row run,String delivery,TimerWork work,TimerFrame frame) {
    var e=entry(run,delivery);
    requireTarget(run,e,work.target());
    var receipt=timers.latest(run.operationId(),e.unitId(),delivery);
    if (receipt!=null && frame.digest().equals(receipt.frameDigest())) return view(run,e);
    if (!"MARK_WAIT".equals(e.phase())) throw conflict("STRICT_ASYNC_TIMER_STALE");
    var marker=decode(e.inputPayload(),StrictAsync.Marker.class);
    var slot=due(run,e,marker);
    var previous=operations.previous(run.operationId(),e.stageId(),e.unitId(),e.inputSeq());
    var prior=basis(previous);
    if (receipt!=null) {
      if (!"CONFIRMED".equals(receipt.phase())) throw conflict("STRICT_ASYNC_TIMER_STALE");
      var priorTimer=timerFrame(receipt);
      prior=new Basis(priorTimer.stateSeq(),priorTimer.digest(),priorTimer.state());
    }
    if (!"WATERMARK".equals(marker.kind()) || !protectedInput(previous) || slot==null || !timer(slot).equals(work.timer())
        || !work.registration().deliveryId().equals(slot.registrationDelivery()) || marker.position()!=work.watermarkMillis()
        || !prior.digest().equals(work.previousFrameDigest()) || prior.seq()!=work.previousStateSeq()
        || frame.stateSeq()!=prior.seq()+1 || !frame.previousFrameDigest().equals(prior.digest())
        || !frame.registrationDigest().equals(work.registration().digest()) || !frame.timer().equals(work.timer()))
      throw conflict("STRICT_ASYNC_TIMER_STALE");
    var contract=route(run).output().edge().contract();
    frame.events().forEach(event->EVENTS.requireContract(EVENTS.decode(event),contract));
    changed(timers.consume(slot,delivery,frame.stateSeq(),frame.digest(),WorkerPreparationCodec.write(frame)));
    return read(run,delivery);
  }

  private static ExecutionRound.Timer timer(StrictAsyncTimerMapper.Slot slot) {
    var t=decode(slot.timerPayload(),ExecutionRound.Timer.class);
    if (t.generation()!=slot.generation() || !t.timerName().value().equals(slot.timerName())
        || t.dueTime().instant().toEpochMilli()!=slot.dueMillis()) throw conflict("STRICT_ASYNC_TIMER_CHANGED");
    return t;
  }
  private static TimerFrame timerFrame(StrictAsyncTimerMapper.Slot slot) {
    var f=decode(slot.framePayload(),TimerFrame.class);
    if (!f.digest().equals(slot.frameDigest()) || f.stateSeq()!=slot.stateSeq() || !f.timer().equals(timer(slot)))
      throw conflict("STRICT_ASYNC_TIMER_CHANGED");
    return f;
  }

  String recoveryDigest(Row run,boolean verify) {
    // 每页最多八件大载荷。由持久 A 帧反查定时器槽是否齐全，不能只对缺件后的目录重新求摘要。
    var evidence = new ArrayList<String>();
    var debug=DebugStrictScope.load(operations,run);
    if (debug!=null) evidence.add(SampleRound.hash(WorkerPreparationCodec.write(debug.state)));
    var registered=new HashMap<TimerKey,String>();
    var sequence=new HashMap<String,Long>();
    for (int offset=0;;offset+=8) {
      var page=operations.page(run.operationId(),offset);
      for (var e : page) {
        evidence.add(SampleRound.hash(WorkerPreparationCodec.write(e)));
        if (!verify) continue;
        if (e.inputSeq()!=sequence.merge(e.unitId(),1L,Long::sum)) throw conflict("STRICT_ASYNC_RECOVERY_INPUT_MISSING");
        if (!"ADMITTED".equals(e.phase()) && !e.phase().startsWith("MARK_")) {
          var frame=start(run,e);
          for (var change : frame.timerChanges()) {
            if (change.action()==ExecutionFrame.TimerAction.REGISTER) {
              var timer=change.timer();
              registered.put(new TimerKey(e.unitId(),timer.timerName().value(),timer.generation(),e.deliveryId()),
                  SampleRound.hash(WorkerPreparationCodec.write(timer)));
            }
          }
        }
        if ("ENDED".equals(e.phase()) || "PROTECTED_END".equals(e.phase())) end(e);
        if (e.phase().startsWith("MARK_") && !e.phase().equals("MARK_WAIT")) control(e);
        if (Set.of("RESULT_COMMITTED","RECEIVED","ENDED","PROTECTED_END").contains(e.phase())) result(e);
      }
      if (page.size()<8) break;
    }
    for (int offset=0;;offset+=8) {
      var page=timers.page(run.operationId(),offset);
      for (var slot : page) {
        evidence.add(SampleRound.hash(WorkerPreparationCodec.write(slot)));
        if (!verify) continue;
        var key=new TimerKey(slot.unitId(),slot.timerName(),slot.generation(),slot.registrationDelivery());
        if (!SampleRound.hash(WorkerPreparationCodec.write(timer(slot))).equals(registered.remove(key)))
          throw conflict("STRICT_ASYNC_RECOVERY_TIMER_MISMATCH");
        if (Set.of("CONSUMED","CONFIRMED").contains(slot.phase())) timerFrame(slot);
      }
      if (page.size()<8) break;
    }
    if (!registered.isEmpty()) throw conflict("STRICT_ASYNC_RECOVERY_TIMER_MISSING");
    return SampleRound.hash(WorkerPreparationCodec.write(evidence));
  }

  private record TimerKey(String unit,String name,long generation,String source) {}

  boolean unsettled(Row run) { return operations.unsettled(run.operationId()) > 0 || timers.activeCount(run.operationId()) > 0; }

  private static Outcome timeout(StrictAsyncMapper.Entry e,Target target) {
    if (e.attemptId()!=null)
      return new Outcome(e.requestId(),e.attemptId(),e.sessionId(),e.branchId(),e.ownerEpoch(),"TIMEOUT",null);
    // 从未外发的超时由逻辑截止点触发，物理 attemptNo 仍为 0，避免生成虚假的外部请求。
    String cause="deadline-"+SampleRound.hash(e.requestId()).substring(7);
    return new Outcome(e.requestId(),cause,target.sessionId(),target.branchId(),target.ownerEpoch(),"TIMEOUT",null);
  }

  private record ResultProof(ResultFrame frame,String digest) {}
  private static String proof(StartFrame start,Outcome candidate,Long observed) {
    var frame=new ResultFrame(start.digest(),start.stateSeq()+1,candidate,observed);
    return WorkerPreparationCodec.write(new ResultProof(frame,frame.digest()));
  }
  private static ResultFrame result(StrictAsyncMapper.Entry e) {
    var proof=decode(e.outcomePayload(),ResultProof.class);
    var f=proof.frame();
    if (f==null || !f.digest().equals(proof.digest()) || !hex(f.startFrameDigest()).equals(e.startDigest())
        || !f.original().requestId().equals(e.requestId()) || !f.original().status().equals(e.outcomeStatus()))
      throw conflict("STRICT_ASYNC_OUTCOME_CHANGED");
    return f;
  }

  private StrictAsync.View view(Row run,StrictAsyncMapper.Entry e) {
    var head = operations.head(run.operationId(),e.stageId(),e.unitId());
    long seq = 0, confirmed = 0, settled = 0;
    if (head != null) {
      boolean end = head.endDigest() != null;
      seq = end ? basis(head).seq() : head.outcomePayload()!=null ? result(head).stateSeq() : start(run,head).stateSeq();
      confirmed = seq - (Set.of("STARTED","RESULT_COMMITTED","ENDED","MARK_COMMITTED").contains(head.phase()) ? 1 : 0);
      settled = end ? head.inputSeq() : head.inputSeq()-1;
    }
    var fired=timers.lastFrame(run.operationId(),e.unitId());
    if (fired!=null && fired.stateSeq()>seq) {
      seq=fired.stateSeq();
      confirmed="CONFIRMED".equals(fired.phase()) ? seq : seq-1;
    }
    Long ownSeq=null;
    if (e.endDigest()!=null) ownSeq=basis(e).seq();
    else if (e.outcomePayload()!=null) ownSeq=result(e).stateSeq();
    else if (e.startDigest()!=null) ownSeq=start(run,e).stateSeq();
    var receipts=e.phase().startsWith("MARK_") ? timers.receipts(run.operationId(),e.unitId(),e.deliveryId()) :
        List.<StrictAsync.TimerReceipt>of();
    return new StrictAsync.View(run.runScope(),e.deliveryId(),e.unitId(),e.inputSeq(),e.phase(),e.requestId(),
        seq,confirmed,settled,e.attemptId(),e.attemptNo(),e.outcomeStatus(),e.deadlineMillis(),
        "MARK_PROTECTED".equals(e.phase()) ? control(e).marker() : null,ownSeq,receipts);
  }

  private record Basis(long seq,String digest,Map<String,String> state) {}
  private static boolean protectedInput(StrictAsyncMapper.Entry e) {
    return e!=null && Set.of("PROTECTED_END","MARK_PROTECTED").contains(e.phase());
  }
  private static StrictAsync.ControlFrame control(StrictAsyncMapper.Entry e) {
    var frame=decode(e.endPayload(),StrictAsync.ControlFrame.class);
    if (!hex(frame.digest()).equals(e.endDigest()) || !frame.unit().equals(e.unitId())
        || frame.inputSeq()!=e.inputSeq() || !frame.marker().deliveryId().equals(e.deliveryId()))
      throw conflict("STRICT_ASYNC_MARKER_CHANGED");
    return frame;
  }
  private static Basis basis(StrictAsyncMapper.Entry e) {
    if (e==null) return new Basis(0,SampleRound.hash(""),Map.of());
    if (e.phase().startsWith("MARK_")) {
      var f=control(e);
      return new Basis(f.stateSeq(),f.digest(),f.state());
    }
    var f=end(e);
    return new Basis(f.stateSeq(),f.digest(),f.state());
  }

  private StartFrame start(Row run,StrictAsyncMapper.Entry e) {
    var f = decode(e.startPayload(),StartFrame.class);
    if (!hex(f.digest()).equals(e.startDigest()) || !f.scope().equals(run.runScope()) || !f.planPayloadDigest().equals(run.planPayloadDigest())
        || !f.unitId().equals(e.unitId()) || !f.deliveryId().equals(e.deliveryId())
        || !f.stageId().equals(e.stageId()) || !f.requestId().equals(e.requestId()) || f.inputSeq()!=e.inputSeq())
      throw conflict("STRICT_ASYNC_START_CHANGED");
    return f;
  }

  private static EndFrame end(StrictAsyncMapper.Entry e) {
    var f = decode(e.endPayload(),EndFrame.class);
    if (!hex(f.digest()).equals(e.endDigest()) || !f.requestId().equals(e.requestId())
        || !hex(f.startFrameDigest()).equals(e.startDigest()) || !result(e).digest().equals(f.outcomeFrameDigest())
        || f.settledCursor()!=e.inputSeq())
      throw conflict("STRICT_ASYNC_END_CHANGED");
    return f;
  }

  private static <T> T decode(String payload, Class<T> type) {
    if (payload==null) throw conflict("STRICT_ASYNC_MATERIAL_MISSING");
    try {
      return WorkerPreparationCodec.read(payload.getBytes(StandardCharsets.UTF_8),type);
    } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
      throw conflict("STRICT_ASYNC_MATERIAL_INVALID");
    }
  }

  private static SampleRound.Route route(Row run) { return StrictAsyncPlan.verify(ExecutionPlanCodec.read(run.spec().frozen())); }
  private static String hex(String digest) { return digest.substring("sha256:".length()); }
  private static Map<String,Object> keys(StrictAsyncMapper.Entry e) {
    var p = new HashMap<String,Object>();
    p.put("operation",e.operationId());
    p.put("delivery",e.deliveryId());
    p.put("digest",e.startDigest());
    p.put("endDigest",e.endDigest());
    return p;
  }
  private static void attemptIdentity(Map<String,Object> p,StrictAsyncMapper.Entry e) {
    p.putAll(Map.of("session",e.sessionId(),"branch",e.branchId(),"epoch",e.ownerEpoch(),
        "attempt",e.attemptId(),"generation",e.attemptNo()));
  }
  private StrictAsyncMapper.Entry entry(Row run,String delivery) {
    var e = operations.find(run.operationId(),delivery);
    if (e == null) throw new RunStartException("STRICT_ASYNC_DELIVERY_NOT_FOUND",404);
    return e;
  }
  private Gate active(Row run) {
    var g = runs.gate(run);
    if (run.phase()!=Phase.PREPARED || g==null || !Gate.RUNNING.equals(g.mode())) throw conflict("STRICT_ASYNC_GATE_REQUIRED");
    return g;
  }
  private Target target(Row run,StrictAsyncMapper.Entry e) {
    return target(run, e, active(run), runs.unitAssignment(run, e.unitId()));
  }

  private Target target(Row run, StrictAsyncMapper.Entry e, Gate g, Assignment owner) {
    if (owner == null || !owner.stageId().equals(e.stageId()) || !Assignment.ARMED.equals(owner.state())) {
      throw conflict("STRICT_ASYNC_OWNER_STALE");
    }
    if (!g.workerId().equals(owner.workerId()) || !g.sessionId().equals(owner.sessionId())) {
      var replica = runs.stageReplicaById(run, owner.replicaId());
      if (replica == null || replica.state() != StageReplica.State.READY && replica.state() != StageReplica.State.DRAINING
          || !replica.stageId().equals(owner.stageId()) || !replica.sessionId().equals(owner.sessionId())
          || !replica.workerId().equals(owner.workerId())) throw conflict("STRICT_ASYNC_OWNER_STALE");
      return new Target(replica.commandId(), replica.sessionId(), run.runId(), replica.commandDigest(), replica.layoutDigest(),
          e.stageId(), e.unitId(), owner.commitBranchId(), owner.ownerEpoch());
    }
    var w = runs.worker(run);
    if (w==null || !g.commandId().equals(w.commandId()) || !g.sessionId().equals(w.sessionId())
        || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(w.state())) throw conflict("STRICT_ASYNC_OWNER_STALE");
    return new Target(w.commandId(),w.sessionId(),run.runId(),w.commandDigest(),g.layoutDigest(),
        e.stageId(),e.unitId(),owner.commitBranchId(),owner.ownerEpoch());
  }
  private void requireTarget(Row run,StrictAsyncMapper.Entry e,Target expected) {
    if (!target(run,e).equals(expected)) throw conflict("STRICT_ASYNC_OWNER_STALE");
  }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
  private static void changed(int rows) { if (rows != 1) throw conflict("STRICT_ASYNC_TRANSITION_STALE"); }
}
