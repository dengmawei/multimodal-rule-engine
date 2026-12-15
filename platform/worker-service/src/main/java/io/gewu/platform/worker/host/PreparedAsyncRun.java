package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.application.PreparationLedger.PreparedAsyncExecution;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 回调在原执行通道串行进入；只读耗时工作借用独立执行器，绝不占用 Unit 回调锁。 */
final class PreparedAsyncRun implements PreparedAsyncExecution {
  record Operation(AsyncValueSchema parameters, AsyncValueSchema result, AsyncValueSchema continuation,
                   List<PackageAsyncExecutor> executors) {}
  private record Pending(Start work, StartFrame frame) {}
  private record Running(String requestId,int number,long deadlineMillis,AtomicBoolean cancelled) {}
  /** 同一已准备命令内的候选回执；控制面的事务和 R 决定该回执能否生效。 */
  private static final class UnitReceipts {
    long sequence;
    String digest;
    String startWork;
    StartFrame startFrame;
    String completionWork;
    EndFrame end;
    String timerWork;
    TimerFrame timer;
    int attemptNo;
    String attemptWork;
    Outcome outcome;

    void requireBasis(long previous,String previousDigest) {
      if (previous < sequence || (previous == sequence && digest != null && !digest.equals(previousDigest)))
        throw new IllegalStateException("STRICT_ASYNC_OBSOLETE_WORK");
    }
  }
  private final WorkerPreparation.Command command;
  private final ExecutionPlan.NodeSpec node;
  private final SampleRound.Route route;
  private final Operator operator;
  private final AsyncResultAware completion;
  private final OperatorExecutionContext context;
  private final Operation operation;
  private final DeviceAreaProvider provider;
  private final ClassLoader loader;
  private final AutoCloseable resources;
  private final AppendEventJsonCodec events = new AppendEventJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private final Map<String,Pending> pending = new HashMap<>();
  private final Map<String,Running> attempts = new HashMap<>();
  private final Map<String,UnitReceipts> receipts = new HashMap<>();
  private final Deque<PackageAsyncExecutor> available;
  private boolean closing;

  PreparedAsyncRun(WorkerPreparation.Command command, ExecutionPlan.NodeSpec node, SampleRound.Route route,
      Operator operator, OperatorExecutionContext context, Operation operation, DeviceAreaProvider provider,
      ClassLoader loader, AutoCloseable resources) {
    this.command=command;
    this.node=node;
    this.route=route;
    this.operator=operator;
    if (node.resolved().requiredCapabilities().contains("EVENT_TIME_TIMER_V1") && !(operator instanceof TimerAware))
      throw new IllegalArgumentException("ASYNC_TIMER_CALLBACK_UNAVAILABLE");
    if (!(operator instanceof AsyncResultAware aware)) throw new IllegalArgumentException("ASYNC_RESULT_CALLBACK_REQUIRED");
    completion=aware;
    this.context=context;
    this.operation=operation;
    this.provider=provider;
    this.loader=loader;
    this.resources=resources;
    available=new ArrayDeque<>(operation.executors());
  }

  @Override public synchronized StartFrame start(Start work, InitialUnitPreparation.Layout layout) {
    var event = validate(work.target(),work.event(),layout);
    var saved = receipts(work.target());
    if (digest(work).equals(saved.startWork)) return saved.startFrame;
    saved.requireBasis(work.previousStateSeq(),work.previousFrameDigest());
    var current = pending.get(work.target().unitId());
    if (current != null) {
      if (work.equals(current.work())) return current.frame();
      throw new IllegalStateException("STRICT_ASYNC_UNIT_PENDING");
    }
    var state = checkedState(work.state());
    var requestId = StrictAsyncWork.requestId(command.runScope(),work.target().stageId(),work.target().unitId(),
        node.resolved().nodeId().value(),work.deliveryId(),work.inputSeq());
    var intent = new ArrayList<List<String>>(1);
    // 同轮登记两次或试图输出，即使包捕获异常也不能提交该轮。
    var rejected = new AtomicBoolean();
    var timers = new AsyncRoundTimers(node.resolved().nodeId(),work.inputSeq(),work.timers());
    context.enterAsync(event,clock(work.observedMillis()),state,OperatorContext.Kind.EVENT,(id,params,continuation) -> {
      if (!intent.isEmpty() || !node.resolved().asyncOperation().declaration().id().equals(id)) {
        rejected.set(true);
        throw new IllegalArgumentException("ASYNC_REQUEST_BINDING_OR_COUNT_INVALID");
      }
      operation.parameters().validate(params);
      requireReadKey(params,event);
      operation.continuation().validate(continuation);
      intent.add(List.of(id,values.encodeTagged(params),values.encodeTagged(continuation)));
    },timers,null);
    try (var invocation = new PluginInvocationScope(loader)) {
      operator.onEvent(new InputEvent(route.input().edge().to().portId().value(),event),(port,value) -> {
        context.current();
        rejected.set(true);
        throw new IllegalStateException("ASYNC_START_OUTPUT_FORBIDDEN");
      });
    } finally { context.exit(); }
    if (rejected.get() || intent.size() != 1) throw new IllegalArgumentException("ASYNC_START_INTENT_REQUIRED");
    var item = intent.get(0);
    var frame = new StartFrame(command.runScope(),work.target().stageId(),work.target().unitId(),
        node.resolved().packageDigest().value(),node.resolved().nodeId().value(),requestId,work.deliveryId(),
        work.inputSeq(),work.previousStateSeq()+1,work.previousFrameDigest(),work.event(),work.observedMillis(),
        work.deadlineMillis(),work.maxAttempts(),item.get(0),item.get(1),item.get(2),state,command.planPayloadDigest(),timers.changes(),
        work.debugFixtureDigest());
    pending.put(frame.unitId(),new Pending(work,frame));
    saved.startWork=digest(work);
    saved.startFrame=frame;
    saved.attemptNo=0;
    saved.attemptWork=null;
    saved.outcome=null;
    return frame;
  }

  @Override public Outcome execute(Attempt attempt, InitialUnitPreparation.Layout layout) {
    var frame = attempt.frame();
    var flag = new AtomicBoolean();
    PackageAsyncExecutor executor;
    String workDigest = digest(attempt);
    synchronized (this) {
      restore(attempt.target(),frame,layout);
      var saved = receipts(attempt.target());
      if (workDigest.equals(saved.attemptWork) && saved.outcome != null) return saved.outcome;
      if (attempt.attemptNo() <= saved.attemptNo) throw new IllegalStateException("STRICT_ASYNC_OBSOLETE_WORK");
      if (attempts.containsKey(attempt.attemptId()) || available.isEmpty())
        throw new IllegalStateException("STRICT_ASYNC_CAPACITY");
      // 已经过期的尝试可能仍在退出。新代次可借用另一执行器，原执行器须保管至实际返回。
      for (var previous : attempts.values()) {
        if (!previous.requestId().equals(frame.requestId())) continue;
        if (previous.number() >= attempt.attemptNo() || previous.deadlineMillis() > attemptNow(attempt))
          throw new IllegalStateException("STRICT_ASYNC_UNIT_PENDING");
        previous.cancelled().set(true);
      }
      executor = available.removeFirst();
      attempts.put(attempt.attemptId(),new Running(frame.requestId(),attempt.attemptNo(),attempt.deadlineMillis(),flag));
      saved.attemptNo=attempt.attemptNo();
      saved.attemptWork=workDigest;
      saved.outcome=null;
    }
    try {
      var answer = invoke(attempt,executor,flag);
      synchronized (this) {
        var saved = receipts(attempt.target());
        if (workDigest.equals(saved.attemptWork)) saved.outcome=answer;
      }
      return answer;
    } finally {
      flag.set(true);
      synchronized (this) {
        available.addLast(executor);
        attempts.remove(attempt.attemptId());
      }
    }
  }

  private Outcome invoke(Attempt attempt,PackageAsyncExecutor executor,AtomicBoolean flag) {
    var frame = attempt.frame();
    var deadline = Instant.ofEpochMilli(attempt.deadlineMillis());
    var ownerThread = Thread.currentThread();
    var readIssued = new AtomicBoolean();
    var parameters = values.decodeTagged(frame.parameters());
    try (var invocation = new PluginInvocationScope(loader)) {
      if (attemptNow(attempt) >= attempt.deadlineMillis()) return outcome(attempt,"TIMEOUT",null);
      var work = new AsyncWorkContext() {
        public String requestId() { return frame.requestId(); }
        public String attemptId() { return attempt.attemptId(); }
        public Instant deadline() { return deadline; }
        public boolean cancelled() { return flag.get(); }
        public PublicValue read(Identity resourceId,PublicValue params) throws Exception {
          // 原工作线程在本次尝试的存活期只可使用登记的固定参数读取一次。
          if (Thread.currentThread() != ownerThread || flag.get() || !parameters.equals(params)
              || !StrictAsyncPlan.PROVIDER.equals(resourceId) || !readIssued.compareAndSet(false,true))
            throw new IllegalStateException("ASYNC_READ_NOT_AUTHORIZED");
          // 模拟只替换已授权资源的一次读取；包执行器和结果校验沿用真实执行通道。
          if (attempt.debugRead() != null)
            return new PublicValue.ObjectValue(Map.of("area",new PublicValue.TextValue(attempt.debugRead().area())));
          return provider.read(node.resourceSnapshots().get(resourceId),params,deadline,flag::get);
        }
      };
      var result = executor.execute(parameters,work);
      if (flag.get()) return outcome(attempt,"CANCELLED",null);
      if (attemptNow(attempt) >= attempt.deadlineMillis()) return outcome(attempt,"TIMEOUT",null);
      operation.result().validate(result);
      return outcome(attempt,"SUCCESS",values.encodeTagged(result));
    } catch (SocketTimeoutException timeout) {
      return outcome(attempt,"TIMEOUT",null);
    } catch (InterruptedException cancelled) {
      return outcome(attempt,"CANCELLED",null);
    } catch (Exception failed) {
      return outcome(attempt,"FAILED",null);
    }
  }

  @Override public synchronized EndFrame complete(Complete work, InitialUnitPreparation.Layout layout) {
    var frame = work.frame();
    var saved = receipts(work.target());
    if (!closing && digest(work).equals(saved.completionWork)) return saved.end;
    var event = restore(work.target(),frame,layout);
    var outcome = work.outcome();
    attempts.values().stream().filter(run -> run.requestId().equals(frame.requestId()))
        .forEach(run -> run.cancelled().set(true));
    var state = checkedState(frame.state());
    var result = outcome.result() == null ? PublicValue.NullValue.INSTANCE : values.decodeTagged(outcome.result());
    if (outcome.status().equals("SUCCESS")) operation.result().validate(result);
    var callback = new AsyncResultEvent(frame.requestId(),frame.operationId(),AsyncResultEvent.Status.valueOf(outcome.status()),
        result,values.decodeTagged(frame.continuation()));
    var outputs = new ArrayList<String>();
    Long observed = work.resultFrame().observedMillis();
    context.enterAsync(event,clock(observed == null ? frame.observedMillis() : observed),state,OperatorContext.Kind.ASYNC_RESULT,null,null,null);
    try (var invocation = new PluginInvocationScope(loader)) {
      completion.onAsyncResult(callback,collector(event,frame.requestId(),outputs));
    } finally { context.exit(); }
    var end = new EndFrame(frame.requestId(),frame.digest(),work.confirmedStateSeq()+1,frame.inputSeq(),outputs,state,
        work.outcomeFrameDigest());
    pending.remove(frame.unitId());
    saved.sequence=end.stateSeq();
    saved.digest=end.digest();
    saved.completionWork=digest(work);
    saved.end=end;
    return end;
  }

  @Override public synchronized TimerFrame timer(TimerWork work,InitialUnitPreparation.Layout layout) {
    var frame = work.registration();
    var event = validate(work.target(),frame.event(),layout);
    requireFrame(frame);
    var saved = receipts(work.target());
    if (digest(work).equals(saved.timerWork)) return saved.timer;
    if (pending.containsKey(work.target().unitId())) throw new IllegalStateException("STRICT_ASYNC_UNIT_PENDING");
    saved.requireBasis(work.previousStateSeq(),work.previousFrameDigest());
    if (!(operator instanceof TimerAware aware) || !node.resolved().requiredCapabilities().contains("EVENT_TIME_TIMER_V1"))
      throw new IllegalArgumentException("ASYNC_TIMER_CALLBACK_UNAVAILABLE");

    var timer = work.timer();
    var state = checkedState(work.state());
    var outputs = new ArrayList<String>();
    var w = new PublicValue.TimestampValue(Math.floorDiv(work.watermarkMillis(),1000),
        Math.floorMod(work.watermarkMillis(),1000)*1_000_000);
    context.enterAsync(event,clock(work.observedMillis()==null ? frame.observedMillis() : work.observedMillis()),
        state,OperatorContext.Kind.TIMER,null,null,w);
    try (var invocation = new PluginInvocationScope(loader)) {
      var callback = new TimerEvent(timer.timerName(),timer.dueTime(),timer.generation(),timer.occurrence(),ManagedTimerService.payload(timer));
      aware.onTimer(callback,collector(event,frame.requestId() + "\ntimer\n" + timer.timerName().value(),outputs));
    } finally { context.exit(); }
    var fired = new TimerFrame(frame.digest(),timer,work.previousStateSeq()+1,work.previousFrameDigest(),outputs,state);
    saved.sequence=fired.stateSeq();
    saved.digest=fired.digest();
    saved.timerWork=digest(work);
    saved.timer=fired;
    return fired;
  }

  private OutputCollector collector(EventRecord event,String cause,List<String> outputs) {
    var view = context.current();
    return (port,value) -> {
      view.kind();
      if (!route.output().edge().from().portId().value().equals(port) || outputs.size() >= SampleRound.MAX_OUTPUTS)
        throw new IllegalArgumentException("ASYNC_OUTPUT_PORT_OR_LIMIT");
      String id = "event-" + SampleRound.hash(cause + "\n" + outputs.size()).substring(7);
      var item = new EventRecord(new Identity(id),value,Map.of("parent",event.eventId()));
      events.requireContract(item,route.output().edge().contract());
      outputs.add(events.encode(item));
    };
  }

  private EventRecord restore(Target target,StartFrame frame,InitialUnitPreparation.Layout layout) {
    var event = validate(target,frame.event(),layout);
    var current = pending.get(frame.unitId());
    requireFrame(frame);
    var saved = receipts(target);
    saved.requireBasis(frame.stateSeq()-1,frame.previousFrameDigest());
    if (current != null && !current.frame().equals(frame)) throw new IllegalArgumentException("ASYNC_RECOVERY_BINDING_MISMATCH");
    var parameters = values.decodeTagged(frame.parameters());
    operation.parameters().validate(parameters);
    requireReadKey(parameters,event);
    operation.continuation().validate(values.decodeTagged(frame.continuation()));
    if (current == null) {
      saved.attemptNo=0;
      saved.attemptWork=null;
      saved.outcome=null;
      pending.put(frame.unitId(),new Pending(null,frame));
    }
    return event;
  }

  private UnitReceipts receipts(Target target) {
    var existing = receipts.get(target.unitId());
    if (existing != null) return existing;
    if (receipts.size() >= 256) throw new IllegalStateException("STRICT_ASYNC_CAPACITY");
    var created = new UnitReceipts();
    receipts.put(target.unitId(),created);
    return created;
  }

  private static String digest(Object work) { return SampleRound.hash(WorkerPreparationCodec.write(work)); }

  private void requireFrame(StartFrame frame) {
    if (!command.runScope().equals(frame.scope()) || !command.planPayloadDigest().equals(frame.planPayloadDigest())
        || !node.resolved().packageDigest().value().equals(frame.packageDigest()) || !node.resolved().nodeId().value().equals(frame.nodeId())
        || !node.resolved().asyncOperation().declaration().id().equals(frame.operationId()))
      throw new IllegalArgumentException("ASYNC_RECOVERY_BINDING_MISMATCH");
  }

  private void requireReadKey(PublicValue parameters,EventRecord input) {
    var binding = node.resourceSnapshots().get(StrictAsyncPlan.PROVIDER);
    if (!(parameters instanceof PublicValue.ObjectValue p)
        || !input.entityKey().equals(p.values().get("deviceId"))
        || !binding.description().values().get("dimensionRevision").equals(p.values().get("dimensionRevision")))
      throw new IllegalArgumentException("ASYNC_READ_KEY_OR_REVISION_MISMATCH");
  }

  private EventRecord validate(Target target,String payload,InitialUnitPreparation.Layout layout) {
    var event = events.decode(payload);
    events.requireContract(event,route.input().edge().contract());
    String domain = route.stage().demands().partition().keyDomain().value();
    var expected = InitialUnitPreparation.Unit.keyedUnitId(command.runScope(),route.stage().stageId().value(),
        domain,SampleState.key(domain,event.entityKey()));
    if (closing || !target.unitId().equals(expected) || !target.layoutDigest().equals(layout.digest())
        || !target.stageId().equals(route.stage().stageId().value())) throw new IllegalStateException("WORKER_ROUND_TARGET_MISMATCH");
    return event;
  }

  private Map<String,String> checkedState(Map<String,String> state) {
    var declarations = new HashMap<String,StateDescriptor>();
    node.resolved().stateDescriptors().forEach(d -> declarations.put(d.stateName(),d));
    state.forEach((k,v) -> {
      if (!declarations.containsKey(k)) throw new IllegalArgumentException("ASYNC_STATE_UNDECLARED");
      SampleState.decode(declarations.get(k),v);
    });
    return new TreeMap<>(state);
  }

  private static Outcome outcome(Attempt a,String status,String value) {
    return new Outcome(a.frame().requestId(),a.attemptId(),a.target().sessionId(),a.target().branchId(),
        a.target().ownerEpoch(),status,value);
  }

  private static PublicValue.TimestampValue clock(long ms) { return new PublicValue.TimestampValue(ms/1000,(int)(ms%1000)*1_000_000); }

  private static long attemptNow(Attempt attempt) {
    return attempt.debugRead() == null ? System.currentTimeMillis() : attempt.debugRead().observedMillis();
  }

  @Override public synchronized void close() throws Exception {
    closing=true;
    attempts.values().forEach(run -> run.cancelled().set(true));
    if (!attempts.isEmpty()) throw new IllegalStateException("STRICT_ASYNC_EXECUTOR_STILL_RUNNING");
    resources.close();
  }
}
