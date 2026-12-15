package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.control.domain.TimeDelivery;
import io.gewu.platform.control.domain.StrictAsync;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.control.domain.UnitMigration;
import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.json.AppendEventJsonCodec;
import java.time.Clock;
import java.util.*;
import java.util.function.Function;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 控制面独占启动记录。每次条件推进及其审计同事务保存，远端包操作在事务外进行。 */
public final class MyBatisRunStartStore implements RunStartStore {
  private static final int MAX_AUTOMATIC_INPUT_SEGMENTS = 4;
  private static final int MAX_AUTOMATIC_FRAME_PRUNE_UNITS = 16;
  private final RunStartMapper mapper;
  private final TransactionTemplate transactions;
  private final TransactionTemplate snapshots;
  private final Clock clock;
  private final long sampleCommitPermitMillis;
  private final int timeCaptureMaxEffects;
  private final boolean independentPositions;
  private final MyBatisSampleIngress ingress;
  private final MyBatisTimeInput timeInput;
  private final MyBatisKafkaIngress kafkaIngress;
  private final MyBatisTimeExecution timeExecution;
  private final MyBatisTimeDelivery timeDelivery;
  private final MyBatisStrictAsync async;
  private final TimeExecutionMapper recoveryRecords;
  private final StrictAsyncDispatchMapper dispatch;
  private final String dispatchGroup;
  private final MyBatisSampleExecution execution;
  private final MyBatisSampleTermination termination;
  private final MyBatisSampleRecovery recovery;
  private final MyBatisSamplePause pause;
  private final MyBatisSampleCheckpoint checkpoint;
  private final MyBatisSampleResume resume;
  private final MyBatisSampleDelivery delivery;

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock) {
    this(mapper,transactions,clock,null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper,TransactionTemplate transactions,Clock clock,SampleDelivery.Target target) {
    this(mapper,transactions,clock,target,SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS);
  }

  public MyBatisRunStartStore(RunStartMapper mapper,TransactionTemplate transactions,Clock clock,SampleDelivery.Target target,
      long sampleCommitPermitMillis) {
    this(mapper,transactions,clock,target,sampleCommitPermitMillis,SampleExecution.MAX_CAPTURE_EFFECTS);
  }

  public MyBatisRunStartStore(RunStartMapper mapper,TransactionTemplate transactions,Clock clock,SampleDelivery.Target target,
      long sampleCommitPermitMillis,int sampleCaptureMaxEffects) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects, null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects, TimeInputMapper timeMapper) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects, timeMapper, null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects, timeMapper, frameMapper, null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper, TimeDeliveryMapper deliveryMapper) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects,
        timeMapper, frameMapper, deliveryMapper, null, io.gewu.platform.control.domain.StageExchange.MAX_RETAINED_RECORDS);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper, TimeDeliveryMapper deliveryMapper,
      StageExchangeMapper exchangeMapper, int stageExchangeLifetimePositionLimit) {
    this(mapper,transactions,clock,target,sampleCommitPermitMillis,sampleCaptureMaxEffects,timeMapper,frameMapper,
        deliveryMapper,exchangeMapper,stageExchangeLifetimePositionLimit,null,null,null,frameMapper,null,null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper, TimeDeliveryMapper deliveryMapper,
      StageExchangeMapper exchangeMapper, int stageExchangeLifetimePositionLimit,
      StrictAsyncMapper asyncMapper, StrictAsyncTimerMapper timers, StrictAsync.Limits asyncLimits, TimeExecutionMapper recoveryRecords,
      StrictAsyncDispatchMapper dispatch, String dispatchGroup) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects, timeMapper, frameMapper,
        deliveryMapper, exchangeMapper, stageExchangeLifetimePositionLimit, asyncMapper, timers, asyncLimits, recoveryRecords,
        dispatch, dispatchGroup, false);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper, TimeDeliveryMapper deliveryMapper,
      StageExchangeMapper exchangeMapper, int stageExchangeLifetimePositionLimit,
      StrictAsyncMapper asyncMapper, StrictAsyncTimerMapper timers, StrictAsync.Limits asyncLimits, TimeExecutionMapper recoveryRecords,
      StrictAsyncDispatchMapper dispatch, String dispatchGroup, boolean independentPositions) {
    this(mapper, transactions, clock, target, sampleCommitPermitMillis, sampleCaptureMaxEffects, timeMapper, frameMapper,
        deliveryMapper, exchangeMapper, stageExchangeLifetimePositionLimit, asyncMapper, timers, asyncLimits, recoveryRecords,
        dispatch, dispatchGroup, independentPositions, null);
  }

  public MyBatisRunStartStore(RunStartMapper mapper, TransactionTemplate transactions, Clock clock,
      SampleDelivery.Target target, long sampleCommitPermitMillis, int sampleCaptureMaxEffects,
      TimeInputMapper timeMapper, TimeExecutionMapper frameMapper, TimeDeliveryMapper deliveryMapper,
      StageExchangeMapper exchangeMapper, int stageExchangeLifetimePositionLimit,
      StrictAsyncMapper asyncMapper, StrictAsyncTimerMapper timers, StrictAsync.Limits asyncLimits, TimeExecutionMapper recoveryRecords,
      StrictAsyncDispatchMapper dispatch, String dispatchGroup, boolean independentPositions, KafkaIngressMapper kafkaMapper) {
    if (sampleCommitPermitMillis<1000 || sampleCommitPermitMillis>600_000)
      throw new IllegalArgumentException("SAMPLE_COMMIT_PERMIT_RANGE");
    this.mapper = mapper;
    this.independentPositions = independentPositions;
    this.dispatch=dispatch;
    this.dispatchGroup=dispatch==null ? null : new Identity(dispatchGroup).value();
    this.async = asyncMapper == null ? null : new MyBatisStrictAsync(mapper,asyncMapper,timers,asyncLimits,dispatch,this.dispatchGroup);
    this.recoveryRecords = recoveryRecords;
    this.transactions = transactions;
    var manager = transactions.getTransactionManager();
    this.snapshots = manager == null ? transactions : new TransactionTemplate(manager);
    if (manager != null) {
      snapshots.setReadOnly(true);
      snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }
    this.clock = clock;
    this.sampleCommitPermitMillis=sampleCommitPermitMillis;
    this.timeCaptureMaxEffects=sampleCaptureMaxEffects;
    this.ingress = new MyBatisSampleIngress(mapper);
    this.timeInput = timeMapper == null ? null : new MyBatisTimeInput(timeMapper);
    this.kafkaIngress = kafkaMapper == null ? null : new MyBatisKafkaIngress(kafkaMapper, timeInput());
    this.timeExecution = frameMapper == null ? null : new MyBatisTimeExecution(frameMapper, timeInput(),
        exchangeMapper == null ? null : new MyBatisStageExchange(exchangeMapper, stageExchangeLifetimePositionLimit),
        independentPositions);
    this.timeDelivery = deliveryMapper == null ? null : new MyBatisTimeDelivery(mapper, frameMapper, deliveryMapper, target);
    this.delivery = new MyBatisSampleDelivery(mapper,target);
    this.execution = new MyBatisSampleExecution(mapper,ingress,delivery,sampleCaptureMaxEffects);
    this.termination = new MyBatisSampleTermination(mapper,ingress,execution,delivery);
    this.pause = new MyBatisSamplePause(mapper,execution);
    this.recovery = new MyBatisSampleRecovery(mapper,execution,pause);
    this.checkpoint = new MyBatisSampleCheckpoint(mapper,ingress,execution);
    this.resume = new MyBatisSampleResume(mapper,checkpoint,ingress,execution);
  }

  @Override
  public Row accept(Actor actor, Command command) {
    return acceptFresh(actor,command,false);
  }

  @Override
  public Row acceptFresh(Actor actor,Command command) {
    return acceptFresh(actor,command,true);
  }

  private Row acceptFresh(Actor actor,Command command,boolean explicit) {
    authorized(actor);
    try {
      return transactions.execute(status -> {
        var prior = mapper.find(actor, command.requestId());
        if (prior != null) return replay(actor, prior, command);
        mapper.ensureTask(actor, command);
        var task = mapper.lockTask(actor, command.taskId());
        authorized(actor);
        prior = mapper.lock(actor, command.requestId());
        if (prior != null) return replay(actor, prior, command);
        if (!task.graphId().equals(command.graphId())) throw conflict("TASK_GRAPH_CONFLICT");
        if (task.activeRunId() != null) throw conflict("TASK_RUN_ALREADY_ACTIVE");
        if (!explicit && mapper.stoppedRun(actor,command.taskId())!=null) throw conflict("START_MODE_REQUIRED");
        var accepted = new Row(id(), actor.tenantId(), actor.orgId(), actor.spaceId(), actor.actorId(), actor.serviceActor(),
            command.requestId(), command.taskId(), command.graphId(), command.graphRevision(), command.planFingerprint(),
            id(), id(), Phase.ACCEPTED, null, null, null, null);
        changed(mapper.insert(accepted));
        changed(mapper.assignTask(accepted));
        audit(accepted, "START_ACCEPTED");
        return accepted;
      });
    } catch (DuplicateKeyException collision) {
      // 只有已提交且语义相同的原记录可解释唯一键竞争。
      return replay(actor, find(actor, command.requestId()), command);
    }
  }

  @Override
  public Row acceptResume(Actor actor,String sourceRequestId,SampleResume.Request request) {
    var observed=find(actor,sourceRequestId);
    return transactions.execute(status -> {
      // 与停止/取消保持任务槽 → 运行行锁的固定顺序，保证旧范围只有一个可启动声明。
      var task=mapper.lockTask(actor,observed.taskId());
      var source=sameOperation(observed,owned(actor,mapper.lock(actor,sourceRequestId)));
      var prior=mapper.lock(actor,request.requestId());
      authorized(actor);
      if (prior!=null) return resume.replay(source,owned(actor,prior),request);
      if (task.activeRunId()!=null) throw conflict("TASK_RUN_ALREADY_ACTIVE");
      var proof=resume.requireSource(source,request);
      var next=new Row(id(),source.tenantId(),source.orgId(),source.spaceId(),actor.actorId(),actor.serviceActor(),
          request.requestId(),source.taskId(),source.graphId(),source.graphRevision(),source.planFingerprint(),id(),
          source.runScope(),Phase.ACCEPTED,null,null,null,null);
      changed(mapper.insert(next));
      changed(mapper.assignTask(next));
      changed(mapper.insertSampleResume(new SampleResume.Claim(next.operationId(),source.operationId(),proof.checkpointId(),
          proof.materialDigest(),proof.acceptedPosition(),proof.confirmedPrefix(),proof.genesisPrefix(),proof.sdkDigest(),
          SampleResume.State.CLAIMED)));
      audit(next,"SAMPLE_RESUME_ACCEPTED");
      return fixAccepted(actor,next,source.spec());
    });
  }

  @Override
  public SampleResume.PackageOrigin resumePackage(Actor actor,Row row,Reference reference) {
    return advance(actor,row,current -> resume.packageOrigin(current,reference(current,reference)));
  }

  @Override
  public Row find(Actor actor, String requestId) {
    new Identity(requestId);
    authorized(actor);
    return owned(actor, mapper.find(actor, requestId));
  }

  @Override
  public SampleObservation.Progress readSampleObservation(Actor actor, String requestId) {
    var run = find(actor, requestId);
    authorized(actor);
    // 单表读取共享一个非锁定快照，避免把不同提交时点的入箱、确认和输出计数拼在一起。
    var progress = snapshots.execute(status -> mapper.sampleObservation(run));
    if (progress == null) throw new RunStartException("START_REQUEST_NOT_FOUND", 404);
    return progress;
  }

  @Override
  public SampleObservation.Progress readScopedSampleObservation(SampleObservation.Viewer viewer,String operationId) {
    new Identity(operationId);
    authorized(viewer.validUntilMillis());
    // 操作 ID 只定位记录，作用域和服务归属必须同时满足。这里不加载原请求、计划内容或样本载荷。
    var progress = snapshots.execute(status -> mapper.scopedSampleObservation(viewer, operationId));
    authorized(viewer.validUntilMillis());
    if (progress==null) throw new RunStartException("START_REQUEST_NOT_FOUND",404);
    return progress;
  }

  @Override
  public Row fix(Actor actor, Row original, Spec spec) {
    Spec verified = Spec.from(original.command(), spec.frozen());
    if (!verified.equals(spec)) throw new IllegalArgumentException("RUN_SPEC_BINDING_MISMATCH");
    return advance(actor, original, current -> {
      if (current.phase() != Phase.ACCEPTED) {
        if (current.runSpecFingerprint() != null && !current.runSpecFingerprint().equals(spec.fingerprint()))
          throw conflict("RUN_SPEC_ALREADY_FIXED");
        return current;
      }
      return fixAccepted(actor,current,spec);
    });
  }

  private Row fixAccepted(Actor actor,Row current,Spec spec) {
    changed(mapper.fix(current,spec));
    // 在第一次远程获取前固定全部用途及其重试身份。取消可对尚未获取的身份写关闭门。
    for (Binding binding : spec.bindings()) {
      changed(mapper.insertReference(current,new Reference(current.operationId(),id(),id(),binding.digest(),
          binding.operatorType(),binding.catalogGeneration(),binding.validationAttemptId(),ReferenceState.PENDING)));
    }
    audit(current,"RUN_SPEC_FIXED");
    return find(actor,current.requestId());
  }

  @Override
  public List<Reference> references(Actor actor, Row original) {
    return List.copyOf(mapper.references(sameOperation(original, find(actor, original.requestId()))));
  }

  @Override
  public Row recordAcquired(Actor actor, Row original, Reference reference) {
    return advance(actor, original, current -> {
      if (current.phase() != Phase.PREPARING) return current;
      var owned = reference(current, reference);
      if (owned.state() == ReferenceState.PENDING) changed(mapper.referenceState(current, owned, ReferenceState.ACQUIRED));
      return current;
    });
  }

  @Override
  public Row markPrepared(Actor actor, Row original) {
    return advance(actor, original, current -> {
      if (current.phase() != Phase.PREPARING) return current;
      var references = mapper.references(current);
      if (references.isEmpty() || references.stream().anyMatch(ref -> ref.state() != ReferenceState.ACQUIRED))
        throw conflict("RUN_REFERENCES_PENDING");
      return phase(actor, current, Phase.PREPARED, null, "RUN_PACKAGES_PREPARED");
    });
  }

  @Override
  public Row beginAbort(Actor actor, Row original, String reason) {
    if (reason == null || !reason.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("INVALID_ABORT_REASON");
    return advance(actor,original,current -> {
      if (current.phase()==Phase.ABORTING || current.phase()==Phase.ABORTED) return current;
      if (mapper.sampleTermination(current)!=null) throw conflict("SAMPLE_TERMINATION_ALREADY_REQUESTED");
      var gate = mapper.gate(current);
      if (gate != null && current.planPayload() != null
          && InputProgress.usesPointTime(ExecutionPlanCodec.read(current.spec().frozen()))) {
        if (current.phase() == Phase.STOPPING || current.phase() == Phase.COMPLETED || current.phase() == Phase.FINISHED_HELD) {
          throw conflict("TIME_EXECUTION_FINISH_ALREADY_REQUESTED");
        }
        if (timeExecution != null && timeExecution().persistence().hasTimeWorkerRetirements(current.operationId())) {
          throw conflict("TIME_EXECUTION_WORKER_RELEASE_UNPROVEN");
        }
        // 预备阶段可持久接纳取消意图，释放仍受原结算条件约束。已运行的门必须留给输入排空。
        if (Gate.RUNNING.equals(gate.mode())) requireCapturedInputs(current, reason);
      }
      if (gate!=null && Gate.RECOVERING.equals(gate.mode())) throw conflict("SAMPLE_RECOVERY_IN_PROGRESS");
      if (gate!=null && pauseMode(gate.mode())) throw conflict("SAMPLE_PAUSE_USE_STOP");
      if (gate!=null && !Gate.PREPARING.equals(gate.mode()) && delivery.bound(current))
        throw conflict("SAMPLE_DELIVERY_USE_STOP");
      if (gate!=null) revokeInitialUnits(current,gate);
      return phase(actor,current,Phase.ABORTING,reason,"START_ABORT_REQUESTED");
    });
  }

  @Override
  public Snapshot armInitialUnits(Actor actor,Row original,InitialUnitPreparation.Ready readiness) {
    return advance(actor,original,current -> {
      if (current.phase()!=Phase.PREPARED) throw conflict("RUN_PACKAGES_NOT_PREPARED");
      var worker = mapper.worker(current);
      if (worker==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state()))
        throw conflict("WORKER_OPERATORS_NOT_PREPARED");
      var refs = mapper.references(current);
      if (refs.isEmpty() || refs.stream().anyMatch(ref -> ref.state()!=ReferenceState.ACQUIRED))
        throw conflict("RUN_REFERENCES_PENDING");
      var command = worker.wire(current,refs);
      var layout = InitialUnitPreparation.Layout.from(command);
      readiness.require(command,layout);
      var gate = mapper.gate(current);
      if (gate!=null) {
        if (!Gate.PREPARING.equals(gate.mode()) || !gate.commandId().equals(worker.commandId())
            || !gate.sessionId().equals(worker.sessionId()) || !gate.layoutDigest().equals(layout.digest()))
          throw conflict("INITIAL_AUTHORITY_DECISION_CONFLICT");
        return snapshot(current,gate);
      }
      // 同一事务在关闭的运行门下建立首个 owner、epoch、提交分支和归属决定。
      gate = new Gate(current.operationId(),current.runId(),current.runScope(),id(),worker.commandId(),worker.workerId(),
          worker.sessionId(),layout.digest(),Gate.PREPARING,1);
      changed(mapper.insertGate(gate));
      if (resume.restore(current,gate,layout)) return snapshot(current,gate);
      var plan = command.plan();
      boolean stageExchange = SamplePlanAdmission.usesStagedTime(plan);
      // 端点声明的键域只约束其记录。来源及捕获仍由固定端点 Unit 持责，计算 Unit 按业务键延迟创建。
      var deferredStages = plan.stages().stream()
          .filter(stage -> stage.demands().partition().keyDomain() != null
              && (!stageExchange || stage.role() == ExecutionPlan.Role.OPERATOR))
          .map(stage -> stage.stageId().value()).collect(java.util.stream.Collectors.toSet());
      for (var unit : layout.units()) {
        if (!deferredStages.contains(unit.stageId())) assign(current, gate, unit);
      }
      if (SamplePlanAdmission.usesBoundedStageTime(plan)) {
        // 首次授权先绑定固定成员。没有原始采样的设备仍接收 W/END 并产生明确的缺失责任。
        for (var stage : MyBatisStageExchange.operatorStages(plan)) {
          var domain = stage.demands().partition().keyDomain().value();
          for (var key : FixedTimeUnitKeys.keys(plan, stage)) {
            var unit = InitialUnitPreparation.Unit.keyed(current.runScope(), current.runId(), stage.stageId().value(),
                "OPERATOR", gate.workerId(), gate.sessionId(), domain, SampleState.key(domain, key));
            assign(current, gate, unit);
          }
        }
      }
      audit(current,"INITIAL_UNIT_AUTHORITY_ARMED");
      return snapshot(current,gate);
    });
  }

  @Override
  public Snapshot readInitialAuthority(Actor actor,Row original) {
    return advance(actor,original,current -> snapshot(current,mapper.gate(current)));
  }

  @Override
  public SampleInput.Receipt stageSample(Actor actor,Row original,SampleInput.Candidate candidate) {
    return advance(actor,original,current -> {
      if (isStrict(current)) throw conflict("STRICT_ASYNC_INPUT_REQUIRED");
      var gate = mapper.gate(current);
      if (current.phase()!=Phase.PREPARED || gate==null || !Gate.PREPARING.equals(gate.mode()))
        throw conflict("SAMPLE_UNIT_AUTHORITY_REQUIRED");
      var proposed = SampleInput.bind(current,snapshot(current,gate),ExecutionPlanCodec.read(current.spec().frozen()),candidate);
      var stored = mapper.sampleSource(current);
      if (stored!=null) {
        if (!stored.equals(proposed.source())) throw conflict("SAMPLE_INPUT_ALREADY_FIXED");
        return sampleReceipt(current,stored);
      }
      // 原启动锁串行化取消与样本固定。清单、全部来源位置和审计同事务持久化。
      changed(mapper.insertSampleSource(proposed.source()));
      if (mapper.insertSampleRecords(proposed.source(),proposed.records())!=proposed.records().size())
        throw new IllegalStateException("SAMPLE_INPUT_STAGE_INCOMPLETE");
      audit(current,"SAMPLE_INPUT_STAGED");
      return proposed.receipt();
    });
  }

  @Override
  public SampleInput.Receipt readSample(Actor actor,Row original) {
    return advance(actor,original,current -> sampleReceipt(current,mapper.sampleSource(current)));
  }

  private SampleInput.Receipt sampleReceipt(Row row,SampleInput.Source source) {
    if (source==null) throw new RunStartException("SAMPLE_INPUT_NOT_FOUND",404);
    if (!row.runId().equals(source.runId()) || !row.runScope().equals(source.runScope())
        || !row.runSpecFingerprint().equals(source.runSpecFingerprint()))
      throw new IllegalStateException("SAMPLE_RUN_BINDING_MISMATCH");
    return new SampleInput.Manifest(source,mapper.sampleRecords(row)).receipt();
  }

  @Override
  public SampleIngress.Ready registerSampleIngress(Actor actor,Row original) {
    return advance(actor,original,run -> {
      if (isStrict(run)) throw conflict("STRICT_ASYNC_INPUT_REQUIRED");
      var gate = mapper.gate(run);
      if (run.phase()!=Phase.PREPARED || gate==null || !Gate.PREPARING.equals(gate.mode()))
        throw conflict("SAMPLE_UNIT_AUTHORITY_REQUIRED");
      if (mapper.sampleResume(run)!=null) return ingress.ready(run);
      var source = sampleReceipt(run,mapper.sampleSource(run)).source();
      var worker = mapper.worker(run);
      if (worker==null || !gate.commandId().equals(worker.commandId()) || !gate.sessionId().equals(worker.sessionId())
          || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state()))
        throw conflict("WORKER_OPERATORS_NOT_PREPARED");
      var command = worker.wire(run,mapper.references(run));
      var layout = InitialUnitPreparation.Layout.from(command);
      var registration = SampleIngress.register(source,gate,layout,command.plan());
      boolean first = mapper.ingressSource(run)==null;
      if (command.plan().stages().stream().anyMatch(stage -> stage.demands().partition().keyDomain()!=null))
        registration=registerKeyedUnits(run,gate,registration,command,first);
      var ready = ingress.register(run,registration);
      if (first) audit(run,"SAMPLE_INGRESS_REGISTERED");
      return ready;
    });
  }

  private SampleIngress.Registration registerKeyedUnits(Row run,Gate gate,SampleIngress.Registration template,
      WorkerPreparation.Command command,boolean first) {
    var route=SampleRound.Route.from(command.plan());
    if (template.lanes().size()!=1) throw conflict("SAMPLE_KEY_ROUTE_UNSUPPORTED");
    var original=template.lanes().get(0);
    var domain=route.stage().demands().partition().keyDomain().value();
    var keys=new TreeSet<String>();
    var codec=new AppendEventJsonCodec();
    for (var material : mapper.sampleRecords(run))
      keys.add(SampleState.key(domain,codec.decode(material.eventPayload()).entityKey()));
    var lanes=new ArrayList<SampleIngress.Lane>();
    var routes=new ArrayList<SampleIngress.KeyRoute>();
    for (String key : keys) {
      var unit=InitialUnitPreparation.Unit.keyed(run.runScope(),run.runId(),route.stage().stageId().value(),"OPERATOR",
          gate.workerId(),gate.sessionId(),domain,key);
      if (first) assign(run,gate,unit);
      var lane=SampleIngress.Lane.initial(run.operationId(),run.runScope(),original.sourceUnitId(),original.edgeId(),
          original.exchangeId(),unit.unitId(),original.inputPortId());
      lanes.add(lane);
      routes.add(new SampleIngress.KeyRoute(run.operationId(),domain,key,lane.laneId(),unit.unitId()));
    }
    lanes.sort(Comparator.comparing(SampleIngress.Lane::laneId));
    return new SampleIngress.Registration(template.source(),lanes,routes);
  }

  private Assignment assign(Row run,Gate gate,InitialUnitPreparation.Unit unit) {
    var assignment = new Assignment(run.operationId(),unit.stageId(),unit.unitId(),unit.replicaId(),
        gate.workerId(),gate.sessionId(),id(),1,1,id(),Assignment.ARMED);
    changed(mapper.insertAssignment(assignment));
    return assignment;
  }

  @Override
  public SampleIngress.Ready readSampleIngress(Actor actor,Row original) {
    return advance(actor,original,ingress::ready);
  }

  @Override
  public SampleIngress.Receipt admitSample(Actor actor,Row original,int sourcePosition) {
    return advance(actor,original,run -> {
      requireDebugIntakeOpen(run);
      var gate = mapper.gate(run);
      if (run.phase()!=Phase.PREPARED || gate==null || !Gate.RUNNING.equals(gate.mode()))
        throw conflict("SAMPLE_RUN_GATE_CLOSED");
      var source = ingress.ready(run).source();
      if (!gate.decisionId().equals(source.gateDecisionId()) || !gate.layoutDigest().equals(source.layoutDigest()))
        throw conflict("SAMPLE_INGRESS_AUTHORITY_STALE");
      // 运行门检查与入箱事务共享父锁，关闭决定提交后，到达的来源不能再取得接管确认。
      return ingress.accept(run,source,sourcePosition);
    });
  }

  @Override
  public SampleIngress.Receipt readSampleAdmission(Actor actor,Row original,int sourcePosition) {
    return advance(actor,original,run -> ingress.receipt(run,sourcePosition));
  }

  @Override
  public InputProgress.View registerTimeInput(Actor actor, Row original, InputProgress.RegistrationRequest request) {
    return advance(actor, original, run -> {
      if (request.partitions().stream().anyMatch(partition -> KafkaIngress.ownsSource(partition.id()))) {
        throw conflict("KAFKA_SOURCE_ADAPTER_REQUIRED");
      }
      requireTimeIntakeOpen(run);
      boolean first = timeInput().bindingAbsent(run);
      var view = timeInput().register(run, actor, request);
      if (first) audit(run, "TIME_INPUT_REGISTERED");
      return view;
    });
  }

  @Override
  public InputProgress.View readTimeInput(Actor actor, Row original) {
    return advance(actor, original, run -> timeInput().read(run, actor));
  }

  @Override
  public InputProgress.Receipt admitTimeInput(Actor actor, Row original, InputProgress.Request request) {
    return advance(actor, original, run -> {
      if (KafkaIngress.ownsSource(request.input().position().sourcePartition().value())) {
        throw conflict("KAFKA_SOURCE_ADAPTER_REQUIRED");
      }
      boolean continuous = MyBatisTimeExecution.continuous(run);
      if (continuous || MyBatisTimeExecution.staged(run)) {
        var previous = timeInput().lookupReplay(run, actor, request);
        if (previous != null) return previous;
      }
      requireDebugIntakeOpen(run);
      requireTimeIntakeOpen(run);
      var admitted = timeInput().accept(run, actor, request);
      // 持续位置以接管记录和前缀证明审计，避免另写一份无法随段回收的逐位置日志。
      if (admitted.created() && !continuous) audit(run, "TIME_INPUT_ACCEPTED");
      return admitted.receipt();
    });
  }

  @Override
  public List<KafkaIngress.Cursor> registerKafkaIngress(Actor actor, Row original, KafkaIngress.Registration registration) {
    return advance(actor, original, run -> {
      if (RunStart.isDebugIdentity(run.requestId())) throw conflict("KAFKA_SOURCE_DEBUG_SCOPE_FORBIDDEN");
      boolean first = kafkaIngress().read(run, actor).isEmpty();
      if (first) requireTimeIntakeOpen(run);
      var checkpoints = kafkaIngress().register(run, actor, registration);
      if (first) {
        if (timeExecution != null) timeExecution.initializeKafkaCaptureProgress(run);
        audit(run, "KAFKA_SOURCE_REGISTERED");
      }
      return checkpoints;
    });
  }

  @Override
  public List<KafkaIngress.Cursor> readKafkaIngress(Actor actor, Row original) {
    return advance("readKafkaIngress", actor, original, run -> kafkaIngress().read(run, actor));
  }

  @Override
  public Gate readKafkaRunGate(Actor actor, Row original) {
    return advance("readKafkaRunGate", actor, original, mapper::gate);
  }

  @Override
  public KafkaIngress.Accepted acceptKafkaIngress(Actor actor, Row original, KafkaIngress.Partition partition,
      long expectedNextOffset, long offset, Integer leaderEpoch, KafkaIngress.Body body) {
    return advance(actor, original, run -> kafkaIngress().accept(run, actor, partition, expectedNextOffset, offset,
        leaderEpoch, body, () -> requireTimeIntakeOpen(run)));
  }

  @Override
  public KafkaIngress.AcceptedBatch acceptKafkaBatch(Actor actor, Row original, KafkaIngress.Partition partition,
      long expectedNextOffset, List<KafkaIngress.PolledRecord> records) {
    return advance("acceptKafkaBatch", actor, original, run -> kafkaIngress().acceptBatch(run, actor, partition, expectedNextOffset,
        records, () -> requireTimeIntakeOpen(run)));
  }

  private MyBatisKafkaIngress kafkaIngress() {
    if (kafkaIngress == null) throw new RunStartException("KAFKA_SOURCE_DISABLED", 503);
    return kafkaIngress;
  }

  @Override
  public List<TimeExecution.Confirmation> pendingKafkaCaptures(Actor actor, Row original) {
    // 已知没有输出时只读账目。快照之后提交的新帧会由直接捕获或下轮查询处理。
    boolean empty = snapshots.execute(status -> {
      var run = sameOperation(original, find(actor, original.requestId()));
      requireKafkaScope(actor, run);
      return timeExecution().kafkaCapturesKnownEmpty(run);
    });
    if (empty) return List.of();

    return advance(actor, original, run -> {
      requireKafkaScope(actor, run);
      return timeExecution().pendingKafkaCaptures(run, () -> timeAuthority(run));
    });
  }

  @Override
  public TimeDelivery.Reservation claimKafkaDelivery(Actor actor, Row original, SampleDelivery.Target expectedTarget) {
    // 空队列无需锁住运行行。查询之后新入队的效果会由下一轮发现，当前快照不授权发送。
    boolean available = snapshots.execute(status -> {
      var run = sameOperation(original, find(actor, original.requestId()));
      if (!kafkaDeliveryOpen(run)) return false;

      requireKafkaScope(actor, run);
      return timeDelivery().pending(run);
    });
    if (!available) return null;

    return advance(actor, original, run -> {
      if (!kafkaDeliveryOpen(run)) return null;

      // 正式领取仍在运行父锁内重新核对来源和最新队首，处理暂停、并发确认及回执未知。
      requireKafkaScope(actor, run);
      return timeDelivery().claimPending(run, expectedTarget);
    });
  }

  private boolean kafkaDeliveryOpen(Row run) {
    if (run.phase() != Phase.PREPARED || !requiresTimeDelivery(run)) return false;

    var gate = mapper.gate(run);
    return gate != null && Gate.RUNNING.equals(gate.mode());
  }

  private void requireKafkaScope(Actor actor, Row run) {
    if (kafkaIngress().read(run, actor).isEmpty()) throw conflict("KAFKA_SOURCE_SCOPE_NOT_BOUND");
  }

  @Override
  public InputProgress.Receipt readTimeInputReceipt(Actor actor, Row original, String deliveryId) {
    return advance(actor, original, run -> timeInput().readReceipt(run, actor, deliveryId));
  }

  @Override
  public InputProgress.SegmentPage timeSegments(Actor actor, Row original, String laneId, long afterSegment, int limit) {
    return advance(actor, original, run -> timeInput().segments(run, actor, laneId, afterSegment, limit));
  }

  @Override
  public InputProgress.ReplayPage replayTimeSegment(Actor actor, Row original, String laneId, long segment, long afterPosition, int limit) {
    return advance(actor, original, run -> timeInput().replay(run, actor, laneId, segment, afterPosition, limit));
  }

  @Override
  public TimeExecution.Retention timeRetention(Actor actor, Row original) {
    return advance(actor, original, run -> {
      requireContinuousTime(run);
      var authority = snapshot(run, mapper.gate(run));
      return timeExecution().retention(run, authority, requiresTimeDelivery(run) && timeDelivery().pending(run));
    });
  }

  @Override
  public boolean compactKafkaInputUnderPressure(Actor actor, Row original) {
    return advance("compactKafkaInputUnderPressure", actor, original, run -> {
      requireContinuousTime(run);
      requireKafkaScope(actor, run);
      var gate = mapper.gate(run);
      if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())) return false;

      var retention = timeInput().retention(run);
      if (!retention.backpressured()) return false;
      int segmentSize = retention.policy().segmentSize();
      var lane = retention.lanes().stream()
          .filter(candidate -> candidate.settled() - candidate.releasedThrough() >= segmentSize)
          .max(java.util.Comparator.comparingLong(candidate -> candidate.settled() - candidate.releasedThrough()))
          .orElse(null);
      if (lane == null) return false;

      boolean external = requiresTimeDelivery(run);
      if (external && timeDelivery().pending(run)) return false;
      long first = retention.policy().segmentOf(lane.releasedThrough() + 1);
      long complete = lane.settled() / segmentSize;
      long last = first + Math.min(complete - first, MAX_AUTOMATIC_INPUT_SEGMENTS - 1L);
      var execution = timeExecution();
      if (external) timeDelivery().requireComplete(run);
      execution.checkpoint(run, snapshot(run, gate), true);
      Long certified = execution.checkpointSettled(run).get(lane.laneId());
      if (certified == null) throw conflict("TIME_RETENTION_LANE_NOT_FOUND");
      // 来源回收和恢复切点的发布仍然原子提交。旧帧的物理清理沿基点中的已回收位置分批续做。
      timeInput().reclaim(run, lane.laneId(), first, last, certified,
          controls -> execution.clearReleasedSourceControls(run, controls));
      audit(run, "TIME_CONTINUOUS_INPUT_AUTO_COMPACTED");
      return true;
    });
  }

  @Override
  public long pruneKafkaReplayFrames(Actor actor, Row original) {
    boolean pending = snapshots.execute(status -> {
      var run = sameOperation(original, find(actor, original.requestId()));
      if (!MyBatisTimeExecution.continuous(run) || !timeExecution().hasUnreclaimedFrames(run)) return false;
      if (requiresTimeDelivery(run) && timeDelivery().pending(run)) throw conflict("TIME_RETENTION_DELIVERY_PENDING");
      return true;
    });
    if (!pending) return 0L;

    return advance("pruneKafkaReplayFrames", actor, original, run -> {
      requireKafkaScope(actor, run);
      var gate = mapper.gate(run);
      if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())) return 0L;
      // 外部交付可能在快照返回之后发生变化。继续使用原先的待交付保护。
      if (requiresTimeDelivery(run)) timeDelivery().requireComplete(run);

      var execution = timeExecution();
      var checkpoints = execution.unreclaimedCheckpoints(run, MAX_AUTOMATIC_FRAME_PRUNE_UNITS);
      if (checkpoints.isEmpty()) return 0L;

      var owners = new HashMap<String, Assignment>();
      for (var owner : mapper.unitAssignments(run, checkpoints.stream().map(TimeExecution.Checkpoint::unitId).toList())) {
        owners.put(owner.unitId(), owner);
      }

      long deleted = 0L;
      for (var checkpoint : checkpoints) {
        var owner = owners.get(checkpoint.unitId());
        if (owner == null || !checkpoint.stageId().equals(owner.stageId())) {
          throw conflict("TIME_EXECUTION_CHECKPOINT_BINDING_MISMATCH");
        }
        if (Assignment.ARMED.equals(owner.state())) deleted += execution.pruneCertifiedFrames(run, owner, checkpoint);
      }
      return deleted;
    });
  }

  @Override
  public TimeExecution.Compaction compactTimeRetention(Actor actor, Row original, TimeExecution.CompactRequest request) {
    return advance(actor, original, run -> {
      requireContinuousTime(run);
      var gate = mapper.gate(run);
      if (gate == null || (run.phase() != Phase.PREPARED && run.phase() != Phase.STOPPED)
          || (!Gate.RUNNING.equals(gate.mode()) && !Gate.PAUSED.equals(gate.mode()))) {
        throw conflict("TIME_RETENTION_GATE_BUSY");
      }
      boolean external = requiresTimeDelivery(run);
      var authority = snapshot(run, gate);
      var execution = timeExecution();
      boolean deliveryPending = external && timeDelivery().pending(run);
      var inputRetention = timeInput().retention(run);
      var lane = inputRetention.lanes().stream().filter(item -> request.laneId().equals(item.laneId())).findFirst()
          .orElseThrow(() -> conflict("TIME_RETENTION_LANE_NOT_FOUND"));
      if (request.segment() <= lane.releasedThrough() / inputRetention.policy().segmentSize()) {
        return new TimeExecution.Compaction(execution.retention(run, authority, deliveryPending),
            lane.releasedThrough(), 0, 0);
      }
      if (deliveryPending) throw conflict("TIME_RETENTION_DELIVERY_PENDING");
      var compacted = compactAtProtectedCut(run, authority, external, request, request.segment());
      audit(run, "TIME_CONTINUOUS_RETENTION_COMPACTED");
      return new TimeExecution.Compaction(execution.retention(run, authority, false), compacted.through(),
          compacted.frames(), compacted.outputs());
    });
  }

  private record CompactedInput(long through, long frames, long outputs) {}

  private CompactedInput compactAtProtectedCut(Row run, Snapshot authority, boolean external,
      TimeExecution.CompactRequest request, long lastSegment) {
    if (external) timeDelivery().requireComplete(run);
    var execution = timeExecution();
    execution.checkpoint(run, authority, true);
    Long certified = execution.checkpointSettled(run).get(request.laneId());
    if (certified == null) throw conflict("TIME_RETENTION_LANE_NOT_FOUND");

    // 发布原因在源材料之前清理。任何失败和后续回收都复用运行父锁，避免部分提交。
    long frames = 0;
    long outputs = 0;
    for (var checkpoint : execution.checkpoints(run, authority)) {
      frames += execution.pruneFrames(run, checkpoint);
      if (request.releaseCapturedOutputs()) outputs += releaseTimeCaptures(run, external, checkpoint);
    }
    long through = timeInput().reclaim(run, request.laneId(), request.segment(), lastSegment, certified);
    return new CompactedInput(through, frames, outputs);
  }

  @Override
  public TimeExecution.Retention releaseTimeCaptures(Actor actor, Row original) {
    return advance(actor, original, run -> {
      requireContinuousTime(run);
      var gate = mapper.gate(run);
      if (gate == null || (run.phase() != Phase.PREPARED && run.phase() != Phase.STOPPED)
          || (!Gate.RUNNING.equals(gate.mode()) && !Gate.PAUSED.equals(gate.mode()))) {
        throw conflict("TIME_RETENTION_GATE_BUSY");
      }
      boolean external = requiresTimeDelivery(run);
      var authority = snapshot(run, gate);
      long deleted = releaseProtectedTimeCaptures(run, authority, external);
      if (deleted > 0) audit(run, "TIME_CONTINUOUS_CAPTURE_RELEASED");
      return timeExecution().retention(run, authority, external && timeDelivery().pending(run));
    });
  }

  @Override
  public boolean releaseKafkaDeliveredCaptures(Actor actor, Row original) {
    return advance(actor, original, run -> {
      requireContinuousTime(run);
      requireKafkaScope(actor, run);
      var gate = mapper.gate(run);
      if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())
          || !requiresTimeDelivery(run)) return false;

      long deleted = releaseProtectedTimeCaptures(run, snapshot(run, gate), true);
      if (deleted == 0) return false;

      audit(run, "TIME_CONTINUOUS_CAPTURE_AUTO_RELEASED");
      return true;
    });
  }

  private long releaseProtectedTimeCaptures(Row run, Snapshot authority, boolean external) {
    var checkpoints = timeExecution().checkpoints(run, authority);
    if (checkpoints.isEmpty()) throw conflict("TIME_RETENTION_CHECKPOINT_PENDING");
    long deleted = 0;
    // 基点后的待捕获效果仍保留。覆盖范围内缺少目标确认时，整次释放随父事务回滚。
    for (var checkpoint : checkpoints) deleted += releaseTimeCaptures(run, external, checkpoint);
    return deleted;
  }

  private long releaseTimeCaptures(Row run, boolean external, TimeExecution.Checkpoint checkpoint) {
    int receipts = external ? timeDelivery().releaseAcknowledged(checkpoint) : 0;
    long captured = timeExecution().pruneCaptures(run, checkpoint);
    if (external && receipts != captured) throw conflict("TIME_RETENTION_DELIVERY_PENDING");
    return captured;
  }

  private static void requireContinuousTime(Row run) {
    if (run.planPayload() == null || !MyBatisTimeExecution.continuous(run)) throw conflict("TIME_CONTINUOUS_PLAN_REQUIRED");
  }

  private void requireDebugIntakeOpen(Row run) {
    if (RunStart.isDebugIdentity(run.requestId()) && !Boolean.FALSE.equals(mapper.debugExpired(run.requestId()))) {
      throw conflict("DEBUG_SESSION_EXPIRED");
    }
  }

  private void requireTimeIntakeOpen(Row run) {
    // 预备阶段只接纳受控输入。旧 Worker 仍须经过原有 PREPARED 及计划能力门。
    if (run.phase() == Phase.PREPARING && run.runSpecFingerprint() != null) return;
    var gate = mapper.gate(run);
    if (run.phase() != Phase.PREPARED
        || (gate != null && !Gate.PREPARING.equals(gate.mode()) && !Gate.RUNNING.equals(gate.mode()))) {
      throw conflict("TIME_INPUT_GATE_CLOSED");
    }
  }

  private MyBatisTimeInput timeInput() {
    if (timeInput == null) throw new RunStartException("TIME_INPUT_DISABLED", 503);
    return timeInput;
  }

  @Override
  public Snapshot activateTime(Actor actor, Row original, InitialUnitPreparation.Ready readiness) {
    return advance(actor, original, run -> {
      timeExecution();
      var gate = mapper.gate(run);
      if (run.phase() != Phase.PREPARED || gate == null
          || (!Gate.PREPARING.equals(gate.mode()) && !Gate.RUNNING.equals(gate.mode()))
          || !InputProgress.usesPointTime(ExecutionPlanCodec.read(run.spec().frozen()))) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }
      timeInput().read(run, actor);
      var worker = mapper.worker(run);
      if (worker == null || !worker.commandId().equals(gate.commandId()) || !worker.sessionId().equals(gate.sessionId())
          || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state())) {
        throw conflict("WORKER_OPERATORS_NOT_PREPARED");
      }
      var command = worker.wire(run, mapper.references(run));
      var layout = InitialUnitPreparation.Layout.from(command);
      readiness.require(command, layout);
      if (!gate.layoutDigest().equals(layout.digest())) throw conflict("TIME_EXECUTION_LAYOUT_CHANGED");
      if (Gate.RUNNING.equals(gate.mode())) return snapshot(run, gate);

      // 原准备命令、引用及输入登记落实后，运行门才允许从 Lane 发现业务责任。
      if (requiresTimeDelivery(run)) {
        if (InputProgress.bounded(command.plan()) || !MyBatisTimeExecution.continuous(run) && !MyBatisTimeExecution.staged(run)) {
          requireBoundedTime(run);
        }
        timeDelivery().bind(run);
      }
      changed(mapper.openSampleGate(gate));
      audit(run, "TIME_EXECUTION_ENABLED");
      return snapshot(run, mapper.gate(run));
    });
  }

  @Override
  public TimeExecution.Issued issueTimeFrame(Actor actor, Row original) {
    return issueTimeFrames(actor, original, 1).get(0);
  }

  @Override
  public List<TimeExecution.Issued> issueKafkaTimeBatch(Actor actor, Row original, int limit) {
    if (limit < 2 || limit > TimeDataBatch.MAX_ROUNDS) throw conflict("TIME_DATA_BATCH_SIZE_INVALID");
    return issueTimeFrames(actor, original, limit);
  }

  private List<TimeExecution.Issued> issueTimeFrames(Actor actor, Row original, int limit) {
    return advance(limit > 1 ? "issueKafkaTimeBatch" : "issueTimeFrame", actor, original, run -> {
      if (limit > 1) requireKafkaScope(actor, run);
      var authority = timeAuthority(run);
      var next = timeExecution().select(run, authority, unit -> {
        var owner = assign(run, authority.gate(), unit);
        audit(run, "TIME_UNIT_AUTHORITY_ARMED");
        return owner;
      }, limit);
      if (next.committed() != null) return List.of(new TimeExecution.Issued(null, null, false, next.committed()));
      if (next.sourceSettled() && !MyBatisTimeExecution.continuous(run)) audit(run, "TIME_INPUT_CONTROL_SETTLED");
      if (next.work() == null) return List.of(new TimeExecution.Issued(null, null, next.sourceSettled(), null));

      var works = new ArrayList<TimeExecutionWork>();
      works.add(primeFirstMigratedWork(run, authority, next.work()));
      for (var selected : next.following()) {
        works.add(primeFirstMigratedWork(run, authority, selected));
      }
      var digests = works.stream().map(TimeExecutionWork::digest).toList();
      long deadline = Math.addExact(mapper.sampleCommitMillis(), sampleCommitPermitMillis);
      var issued = new ArrayList<TimeExecution.Issued>();
      for (int index = 0; index < works.size(); index++) {
        var permit = new TimeExecution.CommitPermit(digests.get(index), deadline);
        issued.add(new TimeExecution.Issued(works.get(index), permit, false, null));
      }
      return List.copyOf(issued);
    });
  }

  @Override
  public DispatchRoute readTimeDispatchRoute(Actor actor, Row original, ExecutionRound.Binding binding) {
    return advance(actor, original, run -> {
      // 签出到派发之间可能换主。持有运行父锁，用同一快照核对目标 Unit、运行门和原 Worker 命令。
      var authority = timeAuthority(run, binding);
      var owner = authority.requireArmedUnit(run, binding);
      var gate = authority.gate();
      var command = gate.usesInitialWorker(owner) ? mapper.worker(run) : null;
      return new DispatchRoute(gate, owner, command);
    });
  }

  @Override
  public DispatchRoute readTimeBatchRoute(Actor actor, Row original, List<ExecutionRound.Binding> bindings) {
    if (bindings.size() < 2 || bindings.size() > TimeDataBatch.MAX_ROUNDS) throw conflict("TIME_DATA_BATCH_SIZE_INVALID");
    return advance("readTimeBatchRoute", actor, original, run -> {
      var gate = mapper.gate(run);
      if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }

      // 签出与网络派发分开。重新核对整批 Unit，当前归属必须都在同一个初始 Worker 会话。
      var owners = mapper.unitAssignments(run, bindings.stream().map(binding -> binding.unitId().value()).toList());
      var authority = new Snapshot(gate, owners);
      for (var binding : bindings) {
        if (!gate.usesInitialWorker(authority.requireArmedUnit(run, binding))) {
          throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
        }
      }
      return new DispatchRoute(gate, authority.requireArmedUnit(run, bindings.get(0)), mapper.worker(run));
    });
  }

  private TimeExecutionWork primeFirstMigratedWork(Row run, Snapshot authority, TimeExecutionWork work) {
    var round = work.round();
    if (!round.crossesRecoveredBranch()) return work;
    var owner = authority.requireArmedUnit(run, round.binding());
    boolean originalOwner = owner.workerId().equals(authority.gate().workerId()) && owner.sessionId().equals(authority.gate().sessionId());
    if (originalOwner && !independentPositions) return work;

    var migration = mapper.switchedUnitMigration(run, owner.unitId(), owner.ownerEpoch() - 1);
    if (migration == null && originalOwner) return work;
    if (migration == null) throw conflict("UNIT_MIGRATION_SWITCH_PROOF_MISSING");
    var proof = migrationCursor(migration).confirmed();
    if (!round.predecessor().equals(proof.through()) || !owner.sessionId().equals(proof.sessionId())) {
      throw conflict("UNIT_MIGRATION_SWITCH_PROOF_MISSING");
    }
    var prefix = new TimeExecutionWork.PrimedPrefix(proof.migrationId(), proof.through(), proof.copyDigest());
    return new TimeExecutionWork(round, work.businessKey(), List.of(), work.safeTarget(), work.inputProgress(),
        work.terminalBoundary(), work.timerCutoff(), null, prefix);
  }

  @Override
  public TimeExecution.Receipt commitTimeFrame(Actor actor, Row original, TimeExecutionWork work,
      ExecutionFrame candidate, TimeExecution.CommitPermit permit) {
    return advance(actor, original, run -> {
      // 发布和终结会判断整个阶段的完成前沿。其他帧只依赖所属 Unit 和运行门。
      var kind = candidate.round().kind();
      var authority = kind == ExecutionRound.Kind.PUBLISH_WATERMARK || kind == ExecutionRound.Kind.FINALIZE
          ? timeAuthority(run) : timeAuthority(run, candidate.round().binding());
      var result = timeExecution().commit(run, authority, work, candidate, permit, mapper::sampleCommitMillis);
      if (result.created() && !MyBatisTimeExecution.continuous(run)) audit(run, "TIME_FRAME_COMMITTED");
      return result.receipt();
    });
  }

  @Override
  public void commitKafkaStateBatch(Actor actor, Row original, List<TimeExecution.Issued> issued,
      TimeDataBatch.Result candidates) {
    var frames = candidates.frames();
    if (issued.size() != frames.size()) throw conflict("TIME_DATA_BATCH_SIZE_INVALID");

    advance("commitKafkaStateBatch", actor, original, run -> {
      var authority = kafkaStateBatchAuthority(actor, run, frames);
      // 逐帧核对许可与前驱，来源前缀一次更新并随整批原子提交。恢复确认仍走独立事务。
      timeExecution().commitDataBatch(run, authority, issued, frames, mapper::sampleCommitMillis);
      return null;
    });
  }

  @Override
  public void confirmKafkaStateBatch(Actor actor, Row original, TimeDataBatch.Result candidates) {
    advance("confirmKafkaStateBatch", actor, original, run -> {
      var frames = candidates.frames();
      var authority = kafkaStateBatchAuthority(actor, run, frames);
      // 独立事务从已提交的原帧确认恢复前沿。这个批次没有待发布的外部效果。
      for (var frame : frames) {
        timeExecution().confirm(run, authority, frame.round().binding(), frame.reference(), () -> mapper.assignments(run));
      }
      return null;
    });
  }

  private Snapshot kafkaStateBatchAuthority(Actor actor, Row run, List<ExecutionFrame> frames) {
    var gate = mapper.gate(run);
    if (independentPositions || run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())
        || !MyBatisTimeExecution.continuous(run) || MyBatisTimeExecution.staged(run)) {
      throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    }
    requireKafkaScope(actor, run);

    var first = frames.get(0).round();
    var units = new java.util.HashSet<String>();
    for (int index = 0; index < frames.size(); index++) {
      var frame = frames.get(index);
      var round = frame.round();
      if (round.kind() != ExecutionRound.Kind.DATA || !frame.outputs().isEmpty()
          || !first.binding().stageId().equals(round.binding().stageId())
          || !units.add(round.binding().unitId().value())) {
        throw conflict("TIME_DATA_BATCH_SCOPE_INVALID");
      }
      var start = first.input().position();
      var position = round.input().position();
      if (!start.laneId().equals(position.laneId()) || !start.sourcePartition().equals(position.sourcePartition())
          || start.sourceEpoch() != position.sourceEpoch() || position.laneSequence() - start.laneSequence() != index
          || position.sourcePosition() - start.sourcePosition() != index) {
        throw conflict("TIME_DATA_BATCH_POSITION_INVALID");
      }
    }
    var authority = new Snapshot(gate, mapper.unitAssignments(run, List.copyOf(units)));
    for (var frame : frames) {
      if (!gate.usesInitialWorker(authority.requireArmedUnit(run, frame.round().binding()))) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }
    }
    return authority;
  }

  @Override
  public TimeExecution.Receipt readTimeFrame(Actor actor, Row original, ExecutionRound.Binding binding, String trigger) {
    new Identity(trigger);
    return advance(actor, original, run -> timeExecution().read(run, timeAuthority(run), binding, trigger));
  }

  @Override
  public TimeExecution.Receipt confirmTimeFrame(
      Actor actor, Row original, ExecutionRound.Binding binding, ExecutionRound.FrameRef frame) {
    return advance(actor, original, run -> {
      // 原运行父锁内先核对帧所属 Unit。只有实际发布阶段进度时才读取其余归属。
      var confirmed = timeExecution().confirm(run, timeAuthority(run, binding), binding, frame,
          () -> mapper.assignments(run));
      if (confirmed.advanced() && !MyBatisTimeExecution.continuous(run)) audit(run, "TIME_FRAME_RECOVERY_CONFIRMED");
      return confirmed.receipt();
    });
  }

  @Override
  public TimeExecution.CaptureReceipt captureTimeFrame(Actor actor, Row original, TimeExecution.Confirmation request) {
    return captureTimeFrame(actor, original, request, false);
  }

  @Override
  public TimeExecution.CaptureReceipt captureKafkaTimeFrame(Actor actor, Row original, TimeExecution.Confirmation request) {
    return captureTimeFrame(actor, original, request, true);
  }

  private TimeExecution.CaptureReceipt captureTimeFrame(Actor actor, Row original, TimeExecution.Confirmation request,
      boolean prepareForAutomaticRelease) {
    return advance(actor, original, run -> {
      if (prepareForAutomaticRelease) requireKafkaScope(actor, run);
      var authority = timeAuthority(run);
      var result = timeExecution().capture(run, authority, request, timeCaptureMaxEffects);
      if (!result.newRows().isEmpty()) {
        boolean external = requiresTimeDelivery(run);
        if (external) timeDelivery().capture(run, result.newRows());

        // 下一帧可能同时产生多条结果。为已捕获前缀预备基点，避免跨过额度时没有可验证的释放位置。
        int checkpointThreshold = prepareForAutomaticRelease && external ? 1 : timeCaptureMaxEffects;
        timeExecution().protectCaptureCapacity(run, authority, checkpointThreshold);
        if (!MyBatisTimeExecution.continuous(run)) audit(run, "TIME_FRAME_EFFECTS_CAPTURED");
      }
      return result.receipt();
    });
  }

  @Override
  public Row freezeTimeCompletion(Actor actor, Row original) {
    return advance(actor, original, run -> {
      if (!isStrict(run)) requireBoundedTime(run);
      var gate = mapper.gate(run);
      if (run.phase() == Phase.COMPLETED || (timeCompletionPhase(run.phase())
          && gate != null && Gate.CLOSED.equals(gate.mode()))) return run;
      if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }
      if (independentPositions && mapper.activeRunMigrations(run)) throw conflict("UNIT_MIGRATION_IN_PROGRESS");
      requireRuntimeComplete(run,gate);
      if (!isStrict(run) && requiresTimeDelivery(run)) timeDelivery().requireComplete(run);
      revokeInitialUnits(run, gate);
      return phase(actor, run, Phase.STOPPING, null, "TIME_EXECUTION_DRAIN_SETTLED");
    });
  }

  @Override
  public Row finishTimeCompletion(Actor actor, Row original) {
    authorized(actor);
    return transactions.execute(status -> {
      mapper.lockTask(actor, original.taskId());
      var run = sameOperation(original, owned(actor, mapper.lock(actor, original.requestId())));
      authorized(actor);
      if (!isStrict(run)) requireBoundedTime(run);
      if (run.phase() == Phase.COMPLETED) return run;
      var gate = mapper.gate(run);
      if (!timeCompletionPhase(run.phase()) || gate == null || !Gate.CLOSED.equals(gate.mode())
          || recoveryRecords.hasTimeWorkerRetirements(run.operationId())
          || mapper.references(run).stream().anyMatch(ref -> ref.state() != ReferenceState.CLOSED)) {
        throw conflict("TIME_EXECUTION_RELEASE_PENDING");
      }
      requireWorkerClosed(run);
      requireRuntimeComplete(run,gate);
      if (!isStrict(run) && requiresTimeDelivery(run)) timeDelivery().requireComplete(run);
      if (run.phase() == Phase.STOPPING) changed(mapper.releaseTask(run));
      return phase(actor, run, Phase.COMPLETED, null, "TIME_EXECUTION_COMPLETED");
    });
  }

  @Override
  public Row holdTimeCompletion(Actor actor, Row original) {
    authorized(actor);
    return transactions.execute(status -> {
      mapper.lockTask(actor, original.taskId());
      var run = sameOperation(original, owned(actor, mapper.lock(actor, original.requestId())));
      authorized(actor);
      if (!isStrict(run)) requireBoundedTime(run);
      var gate = mapper.gate(run);
      if (gate == null || !Gate.CLOSED.equals(gate.mode()) || !timeCompletionPhase(run.phase())
          || !recoveryRecords.hasTimeWorkerRetirements(run.operationId())) {
        throw conflict("TIME_EXECUTION_WORKER_RETIREMENT_REQUIRED");
      }
      if (run.phase() == Phase.FINISHED_HELD) return run;

      // 自然结束已经通过结算检查。任务槽位可释放，旧 Worker 的加载责任继续保护包引用。
      requireRuntimeComplete(run,gate);
      if (!isStrict(run) && requiresTimeDelivery(run)) timeDelivery().requireComplete(run);
      changed(mapper.releaseTask(run));
      return phase(actor, run, Phase.FINISHED_HELD, "TIME_WORKER_RELEASE_UNPROVEN", "TIME_EXECUTION_FINISHED_HELD");
    });
  }

  @Override
  public WorkerCommand timeClosingWorker(Actor actor, Row original, Long stopGateRevision) {
    return advance(actor, original, run -> {
      MyBatisTimeRecovery.requireTime(run);
      var gate = mapper.gate(run);
      if (stopGateRevision != null) {
        if (gate == null || !Gate.PAUSED.equals(gate.mode()) || stopGateRevision != gate.revision()) {
          throw conflict("TIME_STOP_PROOF_MISSING");
        }
        if (run.phase() == Phase.STOPPED) return null;
        if (run.phase() != Phase.STOPPING) throw conflict("TIME_STOP_PROOF_MISSING");
      } else {
        if (run.phase() == Phase.COMPLETED) return null;
        if (gate == null || !Gate.CLOSED.equals(gate.mode()) || !timeCompletionPhase(run.phase())) {
          throw conflict("TIME_EXECUTION_RELEASE_PENDING");
        }
      }

      // 锁内固定关闭命令。旧停机调用即使晚于续跑到达，最多向原 commandId 发出关闭请求。
      var command = mapper.workerBase(run);
      if (command == null || !gate.commandId().equals(command.commandId()) || !gate.sessionId().equals(command.sessionId())) {
        throw conflict("TIME_EXECUTION_WORKER_INVALIDATION_STALE");
      }
      return command;
    });
  }

  @Override
  public boolean timeWorkerRetired(Actor actor, Row original, WorkerCommand expected) {
    return advance(actor, original, run -> {
      MyBatisTimeRecovery.requireTime(run);
      var current = mapper.workerBase(run);
      if (!expected.equals(current)) throw conflict("TIME_EXECUTION_WORKER_INVALIDATION_STALE");
      return timeRecovery().workerRetired(run, current);
    });
  }

  @Override
  public boolean hasTimeWorkerRetirements(Actor actor, Row original) {
    return advance(actor, original, run -> {
      MyBatisTimeRecovery.requireTime(run);
      return recoveryRecords.hasTimeWorkerRetirements(run.operationId());
    });
  }

  @Override
  public void invalidateTimeWorker(Actor actor, Row original, WorkerCommand expected,
      WorkerPreparation.IdentityProof target) {
    advance(actor, original, run -> {
      MyBatisTimeRecovery.requireTime(run);
      var gate = mapper.gate(run);
      var worker = mapper.worker(run);
      if (!timeCompletionPhase(run.phase()) || gate == null
          || (!Gate.CLOSED.equals(gate.mode()) && !Gate.PAUSED.equals(gate.mode()))
          || worker == null || !worker.commandId().equals(expected.commandId()) || !worker.sessionId().equals(gate.sessionId())
          || !worker.commandId().equals(gate.commandId()) || worker.sessionId().equals(target.sessionId())) {
        throw conflict("TIME_EXECUTION_WORKER_INVALIDATION_STALE");
      }

      // 新身份经固定 Worker 端点认证。运行门已关闭，该证据只能证明旧命令无权继续。
      if (!timeRecovery().closedOrRetired(run, worker)) {
        timeRecovery().retireWorker(worker, target.sessionId(), gate.revision());
        audit(run, "TIME_WORKER_EXECUTION_INVALIDATED");
      }
      return null;
    });
  }

  private void requireRuntimeComplete(Row run,Gate gate) {
    if (isStrict(run)) {
      if (strict().unsettled(run)) throw conflict("STRICT_ASYNC_RESPONSIBILITY_RETAINED");
    } else timeExecution().requireCompleted(run,snapshot(run,gate));
  }

  private static boolean timeCompletionPhase(Phase phase) {
    return phase == Phase.STOPPING || phase == Phase.FINISHED_HELD;
  }

  private static void requireBoundedTime(Row run) {
    if (run.planPayload() == null) throw conflict("TIME_EXECUTION_BOUNDED_PLAN_REQUIRED");
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    if (!InputProgress.usesPointTime(plan) || !InputProgress.bounded(plan)) {
      throw conflict("TIME_EXECUTION_BOUNDED_PLAN_REQUIRED");
    }
  }

  @Override
  public TimeExecution.Results readTimeResults(SampleResultPolicy.Reader reader, String requestId, int limit,
      SampleResultPolicy policy) {
    return timeResults(reader, requestId, false, limit, policy);
  }

  @Override
  public TimeDelivery.Summary readTimeDeliverySummary(SampleResultPolicy.Reader reader, String ref, boolean byOperation) {
    return auditedResult(reader, ref, byOperation, "TIME_DELIVERY_SUMMARY_READ", run -> timeDelivery().summary(run));
  }

  @Override
  public TimeDelivery.Progress readTimeDelivery(SampleResultPolicy.Reader reader, String ref, boolean byOperation,
      String effectId) {
    return auditedResult(reader, ref, byOperation, "TIME_DELIVERY_EFFECT_READ", run -> timeDelivery().read(run, effectId));
  }

  @Override
  public TimeDelivery.Work authorizeTimeDelivery(Actor actor, Row original, String effectId) {
    return advance(actor, original, run -> timeDelivery().authorize(run, effectId));
  }

  @Override
  public TimeDelivery.Reservation reserveTimeDelivery(Actor actor, Row original, TimeDelivery.Work work) {
    return advance(actor, original, run -> timeDelivery().reserve(run, work));
  }

  @Override
  public TimeDelivery.Progress observeTimeDelivery(Actor actor, Row original, TimeDelivery.Work work,
      SampleDelivery.Receipt receipt, boolean protect) {
    return advance(actor, original, run -> timeDelivery().observe(run, work, receipt, protect));
  }

  private MyBatisTimeDelivery timeDelivery() {
    if (timeDelivery == null) throw new RunStartException("TIME_DELIVERY_DISABLED", 503);
    return timeDelivery;
  }

  private static boolean requiresTimeDelivery(Row run) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    return InputProgress.usesPointTime(plan) && plan.nodes().stream().anyMatch(node ->
        node.role() == io.gewu.platform.plan.ExecutionPlan.Role.SINK
            && SampleDelivery.CONNECTOR_PROFILE.equals(node.connector().profile().value()));
  }

  @Override
  public TimeExecution.Results readScopedTimeResults(SampleResultPolicy.Reader reader, String operationId, int limit,
      SampleResultPolicy policy) {
    return timeResults(reader, operationId, true, limit, policy);
  }

  private TimeExecution.Results timeResults(SampleResultPolicy.Reader reader, String identity, boolean byOperation, int limit,
      SampleResultPolicy policy) {
    return auditedResult(reader, identity, byOperation, "TIME_EXECUTION_RESULTS_READ", run -> {
      // 持续结果没有 H，仍使用原作用域、读取策略和审计。其他旧的无界夹具保持原准入。
      if (!MyBatisTimeExecution.continuous(run) && !MyBatisTimeExecution.staged(run)) requireBoundedTime(run);
      return timeExecution().results(run, limit, policy);
    });
  }

  @Override
  public TimeExecution.Recovery recoverTimeUnit(Actor actor, Row original, ExecutionRound.Binding binding) {
    return advance(actor, original, run -> timeExecution().recover(run, timeAuthority(run), binding));
  }

  @Override
  public io.gewu.platform.control.domain.TimeRecovery.Reply beginTimeRecovery(Actor actor, Row run,
      io.gewu.platform.control.domain.TimeRecovery.Request request, WorkerPreparation.IdentityProof target) {
    authorized(actor);
    return transactions.execute(status -> {
      mapper.lockTask(actor, run.taskId());
      var current = sameOperation(run, owned(actor, mapper.lock(actor, run.requestId())));
      authorized(actor);
      if (independentPositions && recoveryRecords != null
          && recoveryRecords.timeRecovery(current.operationId(), request.recoveryId()) == null) {
        if (mapper.activeRunMigrations(current)) throw conflict("UNIT_MIGRATION_IN_PROGRESS");
        var gate = mapper.gate(current);
        if (gate != null && current.phase() == Phase.PREPARED && mapper.assignments(current).stream().anyMatch(owner ->
            Assignment.ARMED.equals(owner.state())
                && (!gate.workerId().equals(owner.workerId()) || !gate.sessionId().equals(owner.sessionId())))) {
          // 多副本运行中的故障优先迁移失效归属。原整次运行恢复入口不能覆盖未故障 Unit。
          throw conflict("TIME_RECOVERY_UNIT_SCOPE_REQUIRED");
        }
      }
      return timeRecovery().begin(current, request, target);
    });
  }

  @Override
  public io.gewu.platform.control.domain.TimeRecovery.Reply readTimeRecovery(Actor actor, Row run, String recoveryId) {
    return advance(actor, run, current -> timeRecovery().read(current, recoveryId));
  }

  @Override
  public io.gewu.platform.control.domain.TimeRecovery.Preparation prepareTimeRecovery(Actor actor, Row run, String recoveryId) {
    return advance(actor, run, current -> timeRecovery().prepare(current, recoveryId));
  }

  @Override
  public io.gewu.platform.control.domain.TimeRecovery.Reply activateTimeRecovery(Actor actor, Row run, String recoveryId,
      WorkerPreparation.Receipt receipt, InitialUnitPreparation.Ready ready, List<ExecutionFrame> rehearsed) {
    return advance(actor, run, current -> timeRecovery().activate(current, recoveryId, receipt, ready, rehearsed));
  }

  @Override
  public Snapshot changeTimePause(Actor actor, Row run, long expectedGateRevision, String fingerprint, boolean pause) {
    return advance(actor, run, current -> {
      MyBatisTimeRecovery.requireTime(current);
      if (!fingerprint.equals(current.runSpecFingerprint())) throw conflict("TIME_EXECUTION_RUN_SPEC_MISMATCH");
      var gate = mapper.gate(current);
      String from = pause ? Gate.RUNNING : Gate.PAUSED;
      String to = pause ? Gate.PAUSED : Gate.RUNNING;
      if (current.phase() != Phase.PREPARED || gate == null) throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      if (to.equals(gate.mode()) && gate.revision() - 1 == expectedGateRevision) return snapshot(current, gate);
      if (!from.equals(gate.mode()) || gate.revision() != expectedGateRevision) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }

      // 和帧提交共用运行行锁。已提交帧保留，暂停期间来源和提交许可均不能越过运行门。
      changed(mapper.changeSamplePauseGate(gate, to));
      audit(current, pause ? "TIME_EXECUTION_PAUSED" : "TIME_EXECUTION_RESUMED");
      return snapshot(current, mapper.gate(current));
    });
  }

  private MyBatisTimeRecovery timeRecovery() {
    if (recoveryRecords==null) throw conflict("RUN_RECOVERY_DISABLED");
    return new MyBatisTimeRecovery(mapper, recoveryRecords, timeExecution, async);
  }

  private MyBatisStrictAsync strict() {
    if (async==null) throw conflict("STRICT_ASYNC_RUNTIME_DISABLED");
    return async;
  }

  @Override public Snapshot activateStrict(Actor a, Row r) {
    return advance(a,r,run -> strict().activate(run));
  }
  @Override public void bindDebugStrict(Actor a,Row r,DebugFixture fixture) {
    advance(a,r,run->{ strict().bindDebug(run,fixture); return null; });
  }
  @Override public long advanceDebugClock(Actor a,Row r,String stepId) {
    return advance(a,r,run->strict().advanceClock(run,stepId));
  }
  @Override public StrictAsync.View releaseDebugMock(Actor a,Row r,String stepId) {
    return advance(a,r,run->strict().releaseMock(run,stepId));
  }
  @Override public void cancelDebugStrict(Actor a,Row r) {
    advance(a,r,run->{ strict().cancelDebug(run); return null; });
  }
  @Override public StrictAsync.View admitStrict(Actor a, Row r, StrictAsync.Input input) {
    return advance(a,r,run -> strict().admit(run,input,unit -> assign(run,mapper.gate(run),unit)));
  }
  @Override public StrictAsync.View readStrict(Actor a, Row r, String delivery) {
    return snapshots.execute(status -> strict().read(find(a,r.requestId()),delivery));
  }
  @Override public StrictAsync.PendingPage pendingStrict(Actor a,Row r) {
    return snapshots.execute(status -> strict().pending(find(a,r.requestId())));
  }
  @Override public StrictAsync.View markStrict(Actor a,Row r,StrictAsync.Marker marker) {
    return advance(a,r,run -> strict().marker(run,marker,unit -> assign(run,mapper.gate(run),unit)));
  }
  @Override public StrictAsync.Results strictResults(SampleResultPolicy.Reader reader, String request, String delivery,
      SampleResultPolicy policy) {
    return auditedResult(reader,request,false,"ASYNC_RESULTS_READ",run -> {
      var raw = strict().results(run,delivery);
      var events = raw.events().stream().map(policy::projectPayload).toList();
      return new StrictAsync.Results(raw.runScope(),raw.requestId(),events.equals(raw.events()) ? raw.frameDigest() : null,events);
    });
  }
  @Override public List<TimeExecution.Confirmation> pendingDebugCaptures(Actor actor,Row original) {
    return advance(actor,original,run -> {
      if (!RunStart.isDebugIdentity(run.requestId())) throw conflict("DEBUG_CAPTURE_SCOPE_INVALID");
      return timeExecution().pendingCaptures(run,timeAuthority(run));
    });
  }

  @Override public StrictAsync.Captures debugStrictResults(SampleResultPolicy.Reader reader,String request,int limit,
      SampleResultPolicy policy) {
    return auditedResult(reader,request,false,"DEBUG_ASYNC_RESULTS_READ",run -> strict().debugCaptures(run,limit,policy));
  }
  @Override public StrictAsync.Step nextStrict(Actor a, Row r, String delivery) {
    return advance(a,r,run -> {
      var step=strict().next(run,delivery);
      if (dispatch!=null && Set.of("PROTECTED_END","MARK_PROTECTED").contains(step.view().phase()))
        dispatch.releaseCompleted(run.operationId(),delivery);
      return step;
    });
  }
  @Override public StrictAsync.View commitStrictStart(Actor a, Row r, Start work, StartFrame frame) {
    return advance(a,r,run -> strict().commitStart(run,work,frame));
  }
  @Override public StrictAsync.View receiveStrict(Actor a, Row r, Attempt work, Outcome outcome) {
    return advance(a,r,run -> strict().receive(run,work,outcome));
  }
  @Override public StrictAsync.View commitStrictEnd(Actor a, Row r, Complete work, EndFrame frame) {
    return advance(a,r,run -> strict().commitEnd(run,work,frame));
  }
  @Override public StrictAsync.View commitStrictTimer(Actor a, Row r, String delivery, TimerWork work, TimerFrame frame) {
    return advance(a,r,run -> strict().commitTimer(run,delivery,work,frame));
  }

  @Override public StrictAsync.Lease claimStrict(String serviceActor) {
    return transactions.execute(status -> {
      long now=mapper.sampleCommitMillis();
      var ticket=dispatch.next(dispatchGroup,serviceActor,now);
      if (ticket==null) return null;
      String lease=id();
      // 短租约只负责调度归属，物理外发前会主动交还，使日期到达后的超时通道独立可用。
      return dispatch.reserve(ticket,now,Math.addExact(now,5000),lease)==1 ? new StrictAsync.Lease(ticket,lease) : null;
    });
  }

  private Row dispatchOwner(StrictAsync.Lease lease) {
    var ticket=lease.ticket();
    var row=mapper.lockDispatch(ticket);
    if (!dispatchGroup.equals(ticket.dispatchGroup()) || row==null || !isStrict(row)
        || !dispatch.held(ticket,mapper.sampleCommitMillis(),lease.id())) throw conflict("STRICT_ASYNC_DISPATCH_LEASE_STALE");
    return row;
  }

  @Override public StrictAsync.Step nextStrict(StrictAsync.Lease lease,boolean attemptCapacity) {
    return transactions.execute(status->{
      var step=strict().next(dispatchOwner(lease),lease.ticket().deliveryId(),attemptCapacity);
      if (step.attempt()!=null) changed(dispatch.defer(lease.ticket(),lease.id(),Math.addExact(mapper.sampleCommitMillis(),100)));
      return step;
    });
  }

  @Override public void recordStrict(StrictAsync.Lease lease,StrictAsync.Step step,StrictAsync.Candidate candidate) {
    transactions.executeWithoutResult(status->{
      var ticket=lease.ticket();
      if (step.attempt()!=null) {
        // 原票据已交还；有效性由原 scope、当前执行权、物理 attempt 和库钟共同核对。
        var run=mapper.lockDispatch(ticket);
        if (run==null || !dispatchGroup.equals(ticket.dispatchGroup())) throw conflict("STRICT_ASYNC_DISPATCH_LEASE_STALE");
        strict().receive(run,step.attempt(),candidate.outcome());
        return;
      }
      var row=dispatchOwner(lease);
      var view=step.view();
      if (step.start()!=null) view=strict().commitStart(row,step.start(),candidate.start());
      else if (step.complete()!=null) view=strict().commitEnd(row,step.complete(),candidate.end());
      else if (step.timer()!=null) view=strict().commitTimer(row,ticket.deliveryId(),step.timer(),candidate.timer());

      if (Set.of("PROTECTED_END","MARK_PROTECTED").contains(view.phase())) changed(dispatch.finish(ticket,lease.id()));
      else changed(dispatch.defer(ticket,lease.id(),Math.addExact(mapper.sampleCommitMillis(),100)));
    });
  }
  @Override public void deferStrict(StrictAsync.Lease lease) {
    transactions.executeWithoutResult(status->dispatch.defer(lease.ticket(),lease.id(),Math.addExact(mapper.sampleCommitMillis(),1000)));
  }

  @Override
  public Row beginTimeStop(Actor actor, Row original, long expectedGateRevision, String fingerprint) {
    return advance(actor, original, run -> {
      MyBatisTimeRecovery.requireTime(run);
      if (!fingerprint.equals(run.runSpecFingerprint())) throw conflict("TIME_EXECUTION_RUN_SPEC_MISMATCH");
      var gate = mapper.gate(run);
      if (gate == null) throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      if ((run.phase() == Phase.STOPPING || run.phase() == Phase.STOPPED) && Gate.PAUSED.equals(gate.mode())
          && gate.revision() - 1 == expectedGateRevision) return run;
      if (run.phase() != Phase.PREPARED || gate.revision() != expectedGateRevision
          || (!Gate.RUNNING.equals(gate.mode()) && !Gate.PAUSED.equals(gate.mode()))) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }

      // 暂停式停机保持已接管工作、原包保护和待发效果，绝不合成 INPUT_END 或推进 W。
      changed(mapper.changeSamplePauseGate(gate, Gate.PAUSED));
      return phase(actor, run, Phase.STOPPING, null, "TIME_STOP_REQUESTED");
    });
  }

  @Override
  public Row finishTimeStop(Actor actor, Row original, long stopGateRevision) {
    authorized(actor);
    return transactions.execute(status -> {
      mapper.lockTask(actor, original.taskId());
      var run = sameOperation(original, owned(actor, mapper.lock(actor, original.requestId())));
      authorized(actor);
      var gate = mapper.gate(run);
      if (gate == null || !Gate.PAUSED.equals(gate.mode()) || stopGateRevision != gate.revision()) {
        throw conflict("TIME_STOP_PROOF_MISSING");
      }
      if (run.phase() == Phase.STOPPED) return run;
      if (run.phase() != Phase.STOPPING) {
        throw conflict("TIME_STOP_PROOF_MISSING");
      }
      var worker = mapper.worker(run);
      if (worker != null && !timeRecovery().closedOrRetired(run, worker)) {
        throw conflict("WORKER_PREPARATION_CLOSE_PENDING");
      }
      changed(mapper.releaseTask(run));
      boolean held = recoveryRecords.hasTimeWorkerRetirements(run.operationId());
      return phase(actor, run, Phase.STOPPED, held ? "TIME_WORKER_RELEASE_UNPROVEN" : null,
          "TIME_STOPPED_WITH_RETAINED_SCOPE");
    });
  }

  @Override
  public List<ExecutionFrame.Emission> confirmedTimeOutputs(
      Actor actor, Row original, ExecutionRound.Binding binding, ExecutionRound.FrameRef frame) {
    return advance(actor, original, run -> timeExecution().outputs(run, timeAuthority(run), binding, frame));
  }

  private Snapshot timeAuthority(Row run) {
    return new Snapshot(mapper.gate(run), mapper.assignments(run));
  }

  private Snapshot timeAuthority(Row run, ExecutionRound.Binding binding) {
    var gate = mapper.gate(run);
    var owner = mapper.unitAssignment(run, binding.unitId().value());
    return new Snapshot(gate, owner == null ? List.of() : List.of(owner));
  }

  private MyBatisTimeExecution timeExecution() {
    if (timeExecution == null) throw new RunStartException("TIME_EXECUTION_DISABLED", 503);
    return timeExecution;
  }

  @Override
  public void requireSampleSettled(Actor actor,Row original) {
    advance(actor,original,run -> {
      requireCapturedInputs(run);
      return run;
    });
  }

  private void requireCapturedInputs(Row run) {
    requireCapturedInputs(run, run.reason());
  }

  private void requireCapturedInputs(Row run, String closingReason) {
    if (isStrict(run)) {
      if (strict().unsettled(run)) throw conflict("STRICT_ASYNC_RESPONSIBILITY_RETAINED");
      return;
    }
    if (run.planPayload() != null && InputProgress.usesPointTime(ExecutionPlanCodec.read(run.spec().frozen()))) {
      timeInput().requireSettled(run);
      if ("DEBUG_INPUT_CLOSED".equals(closingReason) && RunStart.isDebugIdentity(run.requestId())) {
        // 调试夹具封口后从原持久范围撤权。普通取消继续使用原有生产责任检查。
        if (!mapper.ownsDebugClosure(run) || requiresTimeDelivery(run) || delivery.bound(run))
          throw conflict("DEBUG_CAPTURE_SCOPE_INVALID");
        timeExecution().requireDebugPrefixSettled(run, timeAuthority(run));
      } else if (timeExecution != null) {
        timeExecution.requireNoActiveResponsibility(run);
      } else if (mapper.gate(run) != null) {
        // 关闭功能开关后也必须保留已获得执行权的运行材料，直到能读取并证明责任已释放。
        throw conflict("TIME_EXECUTION_RELEASE_PROOF_REQUIRED");
      }
    }
    var source=mapper.ingressSource(run);
    if (source==null || source.acceptedPosition()==0) return;
    if (mapper.capturedSampleCount(run)!=source.acceptedPosition())
      throw conflict("SAMPLE_INPUT_SETTLEMENT_REQUIRED");
    // 包用途释放前回读原效果和载荷摘要，计数只用于先拒绝明显未结算的范围。
    for (int position=1;position<=source.acceptedPosition();position++) execution.captured(run,position);
  }

  @Override
  public Snapshot activateSample(Actor actor,Row original,InitialUnitPreparation.Ready workerReady) {
    return advance(actor,original,run -> {
      if (isStrict(run)) throw conflict("STRICT_ASYNC_RUNTIME_REQUIRED");
      var gate=mapper.gate(run);
      if (run.phase()!=Phase.PREPARED || gate==null || (!Gate.PREPARING.equals(gate.mode()) && !Gate.RUNNING.equals(gate.mode())))
        throw conflict("SAMPLE_UNIT_AUTHORITY_REQUIRED");
      var current=snapshot(run,gate);
      if (Gate.RUNNING.equals(gate.mode())) return current;
      var worker=mapper.worker(run);
      var refs=mapper.references(run);
      if (worker==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state())
          || refs.isEmpty() || refs.stream().anyMatch(ref -> ref.state()!=ReferenceState.ACQUIRED))
        throw conflict("WORKER_OPERATORS_NOT_PREPARED");
      execution.prepare(run,current,worker.wire(run,refs),workerReady);
      resume.consume(run);
      audit(run,"SAMPLE_EXECUTION_ENABLED");
      return snapshot(run,mapper.gate(run));
    });
  }

  @Override
  public SampleExecution.IssuedFrame issueSampleFrame(Actor actor,Row original,int position) {
    return advance(actor,original,run -> {
      var frame=execution.issue(run,executionAuthority(run,position),mapper.worker(run),position,clock.millis());
      // 持久帧负责恢复。短期提交许可只随当前协调调用，旧回执不能借用后续重试的期限。
      var permit=SampleExecution.ISSUED.equals(frame.state()) ? new SampleExecution.CommitPermit(frame.workDigest(),
          Math.addExact(mapper.sampleCommitMillis(),sampleCommitPermitMillis)) : null;
      return new SampleExecution.IssuedFrame(frame,permit);
    });
  }

  @Override
  public SampleExecution.Progress commitSampleFrame(Actor actor,Row original,SampleRound.Work work,SampleRound.Result result,
      SampleExecution.CommitPermit permit) {
    return advance(actor,original,run -> execution.commit(run,executionAuthority(run,work.sequence()),work,result,permit));
  }

  @Override
  public SampleExecution.Progress confirmSampleFrame(Actor actor,Row original,int position,String expectedWorkDigest) {
    return advance(actor,original,run -> execution.confirm(run,executionAuthority(run,position),position,expectedWorkDigest));
  }

  @Override
  public SampleRecovery.Decision readSampleRecovery(Actor actor,Row original,String recoveryId) {
    return advance(actor,original,run -> recovery.require(run,recoveryId));
  }

  @Override
  public SampleRecovery.Decision beginSampleRecovery(Actor actor,Row original,String recoveryId,long expectedRevision,
      WorkerPreparation.IdentityProof target) {
    return advance(actor,original,run -> recovery.begin(run,recoveryId,expectedRevision,target));
  }

  @Override
  public SampleRecovery.Decision activateSampleRecovery(Actor actor,Row original,String recoveryId,
      WorkerPreparation.Receipt receipt,InitialUnitPreparation.Ready ready) {
    return advance(actor,original,run -> recovery.activate(run,recoveryId,receipt,ready));
  }

  @Override
  public SamplePause.Progress beginSamplePause(Actor actor,Row original,String pauseId,long expectedRevision) {
    return advance(actor,original,run -> pause.begin(run,pauseId,expectedRevision));
  }

  @Override
  public SamplePause.Progress readSamplePause(Actor actor,Row original,String pauseId) {
    return advance(actor,original,run -> pause.read(run,pauseId));
  }

  @Override
  public SamplePause.Progress settleSamplePause(Actor actor,Row original,String pauseId) {
    return advance(actor,original,run -> pause.settle(run,pauseId));
  }

  @Override
  public SamplePause.Progress resumeSamplePause(Actor actor,Row original,String pauseId,
      WorkerPreparation.Receipt receipt,InitialUnitPreparation.Ready ready) {
    return advance(actor,original,run -> pause.resume(run,pauseId,receipt,ready));
  }

  @Override
  public SampleExecution.Progress readSampleFrame(Actor actor,Row original,int position) {
    return advance(actor,original,run -> execution.frame(run,position).progress());
  }

  @Override
  public SampleExecution.Captured captureSample(Actor actor,Row original,int position) {
    return advance(actor,original,run -> execution.capture(run,executionAuthority(run,position,true),position));
  }

  @Override
  public SampleExecution.Captured readSampleCapture(SampleResultPolicy.Reader reader,String requestId,int position,
      SampleResultPolicy policy) {
    return auditedResult(reader,requestId,false,"SAMPLE_CAPTURE_READ",
        run -> policy.project(execution.captured(run,position)));
  }

  @Override
  public SampleDelivery.Summary sampleDeliverySummary(Actor actor,Row original) {
    return advance(actor,original,delivery::summary);
  }

  @Override
  public SampleDelivery.Progress readSampleDelivery(Actor actor,Row original,String effectId) {
    return advance(actor,original,run -> delivery.read(run,effectId));
  }

  @Override
  public SampleDelivery.Work authorizeSampleDelivery(Actor actor,Row original,String effectId,SampleDelivery.Mode mode) {
    return advance(actor,original,run -> delivery.authorize(run,effectId,mode));
  }

  @Override
  public SampleDelivery.Work reserveSampleDelivery(Actor actor,Row original,SampleDelivery.Work work,SampleDelivery.Mode mode) {
    return advance(actor,original,run -> delivery.reserve(run,work,mode));
  }

  @Override
  public SampleDelivery.Progress acknowledgeSampleDelivery(Actor actor,Row original,SampleDelivery.Work work,SampleDelivery.Receipt receipt) {
    return advance(actor,original,run -> delivery.acknowledge(run,work,receipt));
  }

  private Snapshot executionAuthority(Row run,int position) {
    return executionAuthority(run,position,false);
  }

  private Snapshot executionAuthority(Row run,int position,boolean delivery) {
    var gate=mapper.gate(run);
    if (run.phase()!=Phase.PREPARED || gate==null) throw conflict("SAMPLE_RUN_GATE_CLOSED");
    switch (gate.mode()) {
      case Gate.RUNNING, Gate.DRAINING -> { }
      case Gate.PAUSING -> pause.active(run,gate).requireIssued(position);
      case Gate.PAUSED -> {
        if (!delivery) throw conflict("SAMPLE_RUN_GATE_CLOSED");
        pause.active(run,gate).requireIssued(position);
      }
      default -> throw conflict("SAMPLE_RUN_GATE_CLOSED");
    }
    if (Gate.DRAINING.equals(gate.mode()) && position>Objects.requireNonNull(mapper.sampleTermination(run)).cutoff())
      throw conflict("SAMPLE_DRAIN_CUTOFF");
    return snapshot(run,gate);
  }

  @Override
  public SampleTermination.Progress beginSampleTermination(Actor actor,Row original,SampleTermination.Reason reason) {
    return advance(actor,original,run -> {
      if (run.planPayload() != null && InputProgress.usesPointTime(ExecutionPlanCodec.read(run.spec().frozen()))) {
        throw conflict("TIME_EXECUTION_USE_COMPLETION");
      }
      var decision=mapper.sampleTermination(run);
      if (decision!=null) {
        if (reason!=decision.reason()) throw conflict("SAMPLE_TERMINATION_ALREADY_REQUESTED");
        return termination.progress(run);
      }
      var gate=mapper.gate(run);
      if (run.phase()!=Phase.PREPARED || gate==null || (!Gate.RUNNING.equals(gate.mode())
          && (reason!=SampleTermination.Reason.STOP || !pauseMode(gate.mode()))))
        throw conflict("SAMPLE_RUN_GATE_CLOSED");
      if (pauseMode(gate.mode())) pause.supersede(run,gate);
      termination.begin(run,gate,reason);
      audit(run,reason==SampleTermination.Reason.END ? "SAMPLE_INPUT_END_ACCEPTED" : "SAMPLE_STOP_REQUESTED");
      return termination.progress(run);
    });
  }

  @Override
  public SampleTermination.Progress readSampleTermination(Actor actor,Row original) {
    return advance(actor,original,termination::progress);
  }

  @Override
  public Row freezeSampleTermination(Actor actor,Row original) {
    return advance(actor,original,run -> {
      var progress=termination.progress(run);
      if (run.phase()==Phase.STOPPING || sampleTerminal(run.phase())) return run;
      if (run.phase()==Phase.PREPARED && Gate.RECOVERING.equals(progress.gateMode())) return run;
      if (run.phase()!=Phase.PREPARED || !Gate.DRAINING.equals(progress.gateMode()))
        throw conflict("SAMPLE_TERMINATION_MODE_MISMATCH");
      if (!termination.drained(run,progress)) return run;
      // 正常 STOP 可以留下外部责任。自然 END 须等外部确认，继续保持排空门可结算。
      if (progress.decision().reason()==SampleTermination.Reason.END && progress.deliveryPending()) return run;
      var gate=mapper.gate(run);
      if (progress.decision().reason()==SampleTermination.Reason.STOP)
        checkpoint.freeze(run,progress.decision(),snapshot(run,gate));
      revokeInitialUnits(run,gate);
      return phase(actor,run,Phase.STOPPING,null,"SAMPLE_DRAIN_SETTLED");
    });
  }

  @Override
  public Row finishSampleTermination(Actor actor,Row original) {
    authorized(actor);
    return transactions.execute(status -> {
      mapper.lockTask(actor,original.taskId());
      var run=sameOperation(original,owned(actor,mapper.lock(actor,original.requestId())));
      authorized(actor);
      if (sampleTerminal(run.phase())) return run;
      var progress=termination.progress(run);
      if (run.phase()!=Phase.STOPPING || !Gate.CLOSED.equals(progress.gateMode())
          || progress.pendingPackageReferences()!=0 || !progress.workerClosed() || !termination.drained(run,progress))
        throw conflict("SAMPLE_TERMINATION_RELEASE_PENDING");
      if (progress.decision().reason()==SampleTermination.Reason.STOP) checkpoint.requireReady(run);
      changed(mapper.releaseTask(run));
      var next=progress.decision().reason()==SampleTermination.Reason.END ? Phase.COMPLETED : Phase.STOPPED;
      return phase(actor,run,next,null,next==Phase.COMPLETED ? "SAMPLE_COMPLETED" : "SAMPLE_STOPPED");
    });
  }

  @Override
  public SampleCheckpoint.Progress readSampleCheckpoint(Actor actor,Row original) {
    return advance(actor,original,checkpoint::read);
  }

  @Override
  public SampleCheckpoint.Progress beginDiscardSampleCheckpoint(Actor actor,Row original) {
    return advance(actor,original,checkpoint::beginDiscard);
  }

  @Override
  public SampleCheckpoint.Progress recordSampleCheckpointReference(Actor actor,Row original,String referenceId,
      SampleCheckpoint.PackageProof proof) {
    return advance(actor,original,run -> checkpoint.record(run,referenceId,proof));
  }

  @Override
  public SampleTermination.Report readSampleReport(SampleResultPolicy.Reader reader,String id,boolean byOperation,
      int effectLimit,SampleResultPolicy policy) {
    return auditedResult(reader,id,byOperation,"SAMPLE_REPORT_READ",
        run -> policy.project(termination.report(run,effectLimit)));
  }

  @Override
  public SampleTermination.Check checkSampleResult(SampleResultPolicy.Reader reader,String requestId,int effectLimit,
      int sourcePosition,int outputPosition,String field,String expected) {
    return auditedResult(reader,requestId,false,"SAMPLE_RESULT_CHECK",
        run -> SampleTermination.compare(termination.report(run,effectLimit),sourcePosition,outputPosition,field,expected));
  }

  private <T> T auditedResult(SampleResultPolicy.Reader reader,String identity,boolean byOperation,String event,
      Function<Row,T> project) {
    new Identity(identity);
    authorized(reader.validUntilMillis());
    return transactions.execute(status -> {
      var run=mapper.lockSampleResult(reader,identity,byOperation);
      if(run==null || byOperation && RunStart.isDebugIdentity(run.requestId())) throw new RunStartException("START_REQUEST_NOT_FOUND",404);
      var result=project.apply(run);
      authorized(reader.validUntilMillis());
      // 本地审计提交后才能公开结果。使用实际读取者身份，原运行持有者仍按运行记录归属。
      changed(mapper.auditSampleResult(id(),run,reader,event));
      return result;
    });
  }

  private static boolean sampleTerminal(Phase phase) { return phase==Phase.STOPPED || phase==Phase.COMPLETED; }
  private static boolean closing(Phase phase) { return phase==Phase.ABORTING || phase==Phase.STOPPING; }
  private static boolean pauseMode(String mode) { return Gate.PAUSING.equals(mode) || Gate.PAUSED.equals(mode); }

  private Snapshot snapshot(Row current,Gate gate) {
    if (gate==null) throw new RunStartException("INITIAL_AUTHORITY_NOT_FOUND",404);
    var assignments = mapper.assignments(current);
    if (assignments.isEmpty()) throw new IllegalStateException("INITIAL_AUTHORITY_ASSIGNMENTS_MISSING");
    return new Snapshot(gate,assignments);
  }

  private void revokeInitialUnits(Row row,Gate gate) {
    // 取消与 Worker 释放的网络往返分开，先撤权再发关闭命令。
    var units = snapshot(row,gate).assignments();
    changed(mapper.closeGate(gate));
    if (mapper.revokeAssignments(row)!=units.size()) throw new IllegalStateException("INITIAL_UNIT_REVOKE_FAILED");
    audit(row,"INITIAL_UNIT_AUTHORITY_REVOKED");
  }

  @Override
  public WorkerCommand reserveWorker(Actor actor, Row original, WorkerPreparation.IdentityProof target) {
    return advance(actor,original,current -> {
      if (current.phase()!=Phase.PREPARED) throw conflict("RUN_PACKAGES_NOT_PREPARED");
      var command = mapper.worker(current);
      if (command!=null) return command;
      var point=resume.recoveryPoint(current,target.sdkDigest());
      var wire = current.workerCommand(id(),target.workerId(),target.sessionId(),mapper.references(current),point);
      command = new WorkerCommand(current.operationId(),wire.commandId(),target.workerId(),target.sessionId(),target.sdkDigest(),
          wire.digest(),"ISSUED",point==null ? null : point.sourcePosition(),point==null ? null : point.prefixDigest());
      changed(mapper.insertWorker(command));
      audit(current,"WORKER_PREPARATION_ISSUED");
      return command;
    });
  }

  @Override
  public WorkerCommand worker(Actor actor, Row original) {
    // 命令与恢复前沿来自同一已提交快照。读取期间发生接管时，调用方仍能核验原命令身份。
    return snapshots.execute(status -> mapper.worker(sameOperation(original, find(actor, original.requestId()))));
  }

  @Override
  public StageReplica readStageReplica(Actor actor, Row original, String placementId) {
    new Identity(placementId);
    return snapshots.execute(status -> requiredStageReplica(sameOperation(original, find(actor, original.requestId())),
        placementId));
  }

  @Override
  public List<StageReplica> openStageReplicas(Actor actor, Row original, int limit) {
    if (limit < 1 || limit > 16) throw new IllegalArgumentException("STAGE_REPLICA_BATCH_LIMIT");
    return snapshots.execute(status -> List.copyOf(mapper.openStageReplicas(
        sameOperation(original, find(actor, original.requestId())), limit)));
  }

  @Override
  public StageReplica stageReplicaForUnit(Actor actor, Row original, Assignment owner) {
    return snapshots.execute(status -> {
      var run = sameOperation(original, find(actor, original.requestId()));
      if (!owner.equals(mapper.unitAssignment(run, owner.unitId())) || !Assignment.ARMED.equals(owner.state())) {
        throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      }
      var replica = mapper.stageReplicaById(run, owner.replicaId());
      if (replica == null || replica.state() != StageReplica.State.READY && replica.state() != StageReplica.State.DRAINING
          || !owner.stageId().equals(replica.stageId())
          || !owner.workerId().equals(replica.workerId()) || !owner.sessionId().equals(replica.sessionId())) {
        throw conflict("STAGE_REPLICA_NOT_READY");
      }
      return replica;
    });
  }

  @Override
  public UnitMigration beginUnitMigration(Actor actor, Row original, String migrationId, UnitMigration.Request request) {
    new Identity(migrationId);
    return advance(actor, original, run -> {
      var prior = mapper.unitMigration(run, migrationId);
      if (prior != null) {
        var accepted = new UnitMigration.Request(prior.stageId(), prior.unitId(), prior.targetPlacementId(), prior.sourceEpoch());
        if (!request.equals(accepted)) throw conflict("UNIT_MIGRATION_REQUEST_CONFLICT");
        return prior;
      }

      requireStagePlacementOpen(run);
      var plan = ExecutionPlanCodec.read(run.spec().frozen());
      if (!InputProgress.usesPointTime(plan) && !StrictAsyncPlan.uses(plan)) {
        throw conflict("UNIT_MIGRATION_PROFILE_UNSUPPORTED");
      }
      var target = migrationTarget(run, request.stageId(), request.targetPlacementId());
      var source = mapper.unitAssignment(run, request.unitId());
      if (source == null || !Assignment.ARMED.equals(source.state()) || source.ownerEpoch() != request.expectedOwnerEpoch()
          || !request.stageId().equals(source.stageId())) throw conflict("UNIT_MIGRATION_SOURCE_STALE");
      if (target.state() != StageReplica.State.READY || !source.stageId().equals(target.stageId())
          || source.workerId().equals(target.workerId()) && source.sessionId().equals(target.sessionId())) {
        throw conflict("UNIT_MIGRATION_TARGET_UNAVAILABLE");
      }
      if (mapper.activeUnitMigration(run, source.unitId())) throw conflict("UNIT_MIGRATION_ALREADY_ACTIVE");

      var entry = new UnitMigration(run.operationId(), migrationId, source.stageId(), source.unitId(), target.placementId(),
          source.ownerEpoch(), source.commitBranchId(), source.sessionId(), UnitMigration.State.PRECOPY, null, null, null, null);
      changed(mapper.insertUnitMigration(entry));
      audit(run, "UNIT_MIGRATION_PRECOPY_STARTED");
      return entry;
    });
  }

  @Override
  public UnitMigration readUnitMigration(Actor actor, Row original, String migrationId) {
    new Identity(migrationId);
    return snapshots.execute(status -> requireUnitMigration(sameOperation(original, find(actor, original.requestId())), migrationId));
  }

  @Override
  public StageReplica unitMigrationTarget(Actor actor, Row original, String migrationId) {
    return snapshots.execute(status -> {
      var run = sameOperation(original, find(actor, original.requestId()));
      var entry = requireUnitMigration(run, migrationId);
      return migrationTarget(run, entry.stageId(), entry.targetPlacementId());
    });
  }

  @Override
  public UnitMigration.Step nextUnitMigrationCopy(Actor actor, Row original, String migrationId) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (terminalMigration(entry)) return new UnitMigration.Step(entry, null);
      requireStagePlacementOpen(run);
      var source = migrationSource(run, entry);
      if (isStrict(run)) {
        var basis = strict().migrationBasis(run, source);
        var prepared = migrationPayload(entry.copiedEvidence(), UnitMigration.StrictReady.class);
        return new UnitMigration.Step(entry, null, prepared != null && basis.equals(prepared.basis()) ? null : basis);
      }
      var cursor = migrationCursor(entry);
      var after = cursor.confirmed() == null ? null : cursor.confirmed().through();
      var copy = timeExecution().migrationCopy(run, source, migrationId, after, cursor.pendingThrough());
      if (cursor.pendingThrough() != null) {
        if (copy == null) throw conflict("UNIT_MIGRATION_COPY_EVIDENCE_CHANGED");
        if (!cursor.pendingDigest().equals(copy.digest())) copy = copy.previousWire();
        if (!cursor.pendingDigest().equals(copy.digest())) {
          throw conflict("UNIT_MIGRATION_COPY_EVIDENCE_CHANGED");
        }
        return new UnitMigration.Step(entry, copy);
      }
      if (copy == null) return new UnitMigration.Step(entry, null);

      var staged = new UnitMigration.CopyCursor(cursor.confirmed(), copy.through(), copy.digest());
      changed(mapper.recordUnitMigrationCopy(entry, WorkerPreparationCodec.write(staged)));
      return new UnitMigration.Step(requireUnitMigration(run, migrationId), copy);
    });
  }

  @Override
  public UnitMigration recordUnitMigrationCopy(Actor actor, Row original, String migrationId, TimeUnitPreparation.Copy copy,
      TimeUnitPreparation.Ready proof) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (terminalMigration(entry)) throw conflict("UNIT_MIGRATION_COPY_STALE");
      requireStagePlacementOpen(run);
      var source = migrationSource(run, entry);
      var target = migrationTarget(run, entry.stageId(), entry.targetPlacementId());
      if (target.state() != StageReplica.State.READY || !target.commandId().equals(proof.commandId())
          || !target.sessionId().equals(proof.sessionId()) || !migrationId.equals(proof.migrationId().value())
          || !copy.through().equals(proof.through()) || !copy.digest().equals(proof.copyDigest())) {
        throw conflict("UNIT_MIGRATION_COPY_PROOF_MISMATCH");
      }

      var cursor = migrationCursor(entry);
      var prior = cursor.confirmed();
      if (proof.equals(prior)) return entry;
      var after = prior == null ? null : prior.through();
      var expected = timeExecution().migrationCopy(run, source, migrationId, after, copy.through());
      if (!copy.through().equals(cursor.pendingThrough()) || !copy.digest().equals(cursor.pendingDigest())
          || !Objects.equals(after, copy.after())
          || expected == null || !copy.equals(copy.assignmentRevision() == null ? expected.previousWire() : expected)) {
        throw conflict("UNIT_MIGRATION_COPY_PROOF_MISMATCH");
      }
      changed(mapper.recordUnitMigrationCopy(entry, WorkerPreparationCodec.write(new UnitMigration.CopyCursor(proof, null, null))));
      return requireUnitMigration(run, migrationId);
    });
  }

  @Override
  public UnitMigration recordStrictUnitMigrationReady(Actor actor, Row original, String migrationId,
      UnitMigration.StrictBasis basis, InitialUnitPreparation.Ready proof) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (!isStrict(run) || terminalMigration(entry)) throw conflict("UNIT_MIGRATION_COPY_STALE");
      requireStagePlacementOpen(run);
      var source = migrationSource(run, entry);
      var target = migrationTarget(run, entry.stageId(), entry.targetPlacementId());
      if (!readyTarget(target, proof) || !basis.equals(strict().migrationBasis(run, source))) {
        throw conflict("UNIT_MIGRATION_COPY_PROOF_MISMATCH");
      }
      var ready = new UnitMigration.StrictReady(basis, proof);
      String evidence = WorkerPreparationCodec.write(ready);
      if (evidence.equals(entry.copiedEvidence())) return entry;

      changed(mapper.recordUnitMigrationCopy(entry, evidence));
      return requireUnitMigration(run, migrationId);
    });
  }

  @Override
  public UnitMigration freezeUnitMigration(Actor actor, Row original, String migrationId) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (entry.state() != UnitMigration.State.PRECOPY) return entry;
      requireStagePlacementOpen(run);
      var source = migrationSource(run, entry);
      var cut = isStrict(run) ? strictMigrationCut(run, entry, source) : timeMigrationCut(run, entry, source);

      // C 取本次事务内已结算的位置。未结算的责任仍由原入箱保管。撤权与 F/R 在同一事务保存。
      changed(mapper.fenceUnitAssignment(source));
      changed(mapper.freezeUnitMigration(entry, WorkerPreparationCodec.write(cut), mapper.sampleCommitMillis()));
      audit(run, "UNIT_MIGRATION_SOURCE_FROZEN");
      return requireUnitMigration(run, migrationId);
    });
  }

  private UnitMigration.Cut timeMigrationCut(Row run, UnitMigration entry, Assignment source) {
    var cursor = migrationCursor(entry);
    var copied = cursor.confirmed();
    var cut = timeExecution().migrationCut(run, source);
    if (copied == null || cursor.pendingThrough() != null
        || cut.frame().stateSeq() - copied.through().stateSeq() > TimeUnitPreparation.MAX_FRAMES) {
      throw conflict("UNIT_MIGRATION_PRECOPY_REQUIRED");
    }
    if (!copied.through().equals(cut.frame())) {
      timeExecution().migrationCopy(run, source, entry.migrationId(), copied.through(), cut.frame());
    }
    return cut;
  }

  private UnitMigration.StrictBasis strictMigrationCut(Row run, UnitMigration entry, Assignment source) {
    var basis = strict().migrationBasis(run, source);
    var copied = migrationPayload(entry.copiedEvidence(), UnitMigration.StrictReady.class);
    if (copied == null || !basis.equals(copied.basis())) throw conflict("UNIT_MIGRATION_PRECOPY_REQUIRED");
    return basis;
  }

  @Override
  public UnitMigration switchUnitMigration(Actor actor, Row original, String migrationId) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (terminalMigration(entry)) return entry;
      requireStagePlacementOpen(run);
      if (entry.state() != UnitMigration.State.FROZEN) throw conflict("UNIT_MIGRATION_SOURCE_NOT_FROZEN");
      var source = migrationSource(run, entry);
      var target = migrationTarget(run, entry.stageId(), entry.targetPlacementId());
      // 只重绑同一个 Unit，原输入/效果身份和未迁移 Unit 的授权均保持。旧许可在新分支下无法提交。
      var replacement = new Assignment(run.operationId(), source.stageId(), source.unitId(), target.replicaId(),
          target.workerId(), target.sessionId(), id(), Math.incrementExact(source.ownerEpoch()),
          Math.incrementExact(source.assignmentRevision()), id(), Assignment.ARMED);
      if (isStrict(run)) {
        var frozen = migrationPayload(entry.frozenEvidence(), UnitMigration.StrictBasis.class);
        var copied = migrationPayload(entry.copiedEvidence(), UnitMigration.StrictReady.class);
        if (copied == null || !readyTarget(target, copied.target()) || !frozen.equals(copied.basis())
            || !frozen.equals(strict().migrationBasis(run, source))) {
          throw conflict("UNIT_MIGRATION_FINAL_PROOF_MISMATCH");
        }
      } else {
        var head = requireTimeMigrationProof(run, entry, source, target);
        timeExecution().rebind(run, head, replacement, migrationId);
      }
      changed(mapper.rearmAssignment(source, replacement));
      changed(mapper.switchUnitMigration(entry, mapper.sampleCommitMillis()));
      audit(run, "UNIT_MIGRATION_OWNERSHIP_SWITCHED");
      return requireUnitMigration(run, migrationId);
    });
  }

  private TimeExecution.Head requireTimeMigrationProof(Row run, UnitMigration entry, Assignment source, StageReplica target) {
    var frozen = migrationPayload(entry.frozenEvidence(), UnitMigration.Cut.class);
    var cursor = migrationCursor(entry);
    var copied = cursor.confirmed();
    var head = timeExecution().migrationHead(run, source);
    if (target.state() != StageReplica.State.READY || copied == null || cursor.pendingThrough() != null
        || !copied.commandId().equals(target.commandId()) || !copied.sessionId().equals(target.sessionId())
        || !frozen.frame().equals(copied.through()) || head.stateSeq() != head.confirmedSeq()
        || head.stateSeq() != frozen.frame().stateSeq() || !Objects.equals(head.frameDigest(), head.confirmedDigest())
        || !frozen.frame().digest().value().equals(head.frameDigest())) {
      throw conflict("UNIT_MIGRATION_FINAL_PROOF_MISMATCH");
    }
    return head;
  }

  private static boolean readyTarget(StageReplica target, InitialUnitPreparation.Ready proof) {
    return target.state() == StageReplica.State.READY && target.commandId().equals(proof.commandId())
        && target.sessionId().equals(proof.sessionId()) && target.commandDigest().equals(proof.commandDigest())
        && target.layoutDigest().equals(proof.layoutDigest());
  }

  @Override
  public UnitMigration cancelUnitMigration(Actor actor, Row original, String migrationId) {
    return advance(actor, original, run -> {
      var entry = requireUnitMigration(run, migrationId);
      if (terminalMigration(entry)) return entry;
      var gate = mapper.gate(run);
      if (gate == null || !(run.phase() == Phase.PREPARED && Gate.RUNNING.equals(gate.mode())
          || (run.phase() == Phase.PREPARED || run.phase() == Phase.STOPPING) && Gate.PAUSED.equals(gate.mode()))) {
        throw conflict("UNIT_MIGRATION_CANCEL_NOT_ALLOWED");
      }
      var source = migrationSource(run, entry);
      if (entry.state() == UnitMigration.State.PRECOPY) {
        // 同一 owner 后续可再次发起迁移。提升归属修订，迟到的旧复制不能覆盖下一次准备。
        changed(mapper.fenceUnitAssignment(source));
        source = mapper.unitAssignment(run, source.unitId());
      }
      var renewed = new Assignment(run.operationId(), source.stageId(), source.unitId(), source.replicaId(),
          source.workerId(), source.sessionId(), id(), source.ownerEpoch(), Math.incrementExact(source.assignmentRevision()),
          source.commitBranchId(), Assignment.ARMED);
      changed(mapper.rearmAssignment(source, renewed));
      changed(mapper.cancelUnitMigration(entry));
      audit(run, "UNIT_MIGRATION_CANCELLED");
      return requireUnitMigration(run, migrationId);
    });
  }

  private UnitMigration requireUnitMigration(Row run, String id) {
    new Identity(id);
    var entry = mapper.unitMigration(run, id);
    if (entry == null) throw new RunStartException("UNIT_MIGRATION_NOT_FOUND", 404);
    return entry;
  }

  private StageReplica migrationTarget(Row run, String stageId, String placementId) {
    if (!UnitMigration.INITIAL_PLACEMENT.equals(placementId)) return requiredStageReplica(run, placementId);
    var gate = mapper.gate(run);
    var initial = mapper.worker(run);
    if (gate == null || initial == null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(initial.state())
        || !initial.commandId().equals(gate.commandId()) || !initial.sessionId().equals(gate.sessionId())) {
      throw conflict("UNIT_MIGRATION_TARGET_UNAVAILABLE");
    }

    // 缩容移回原执行进程时复用仍在服务的运行准备命令。不会创建或关闭一份重复的全图加载。
    var command = initial.wire(run, mapper.references(run));
    var layout = InitialUnitPreparation.Layout.from(command);
    var unit = layout.units().stream().filter(candidate -> stageId.equals(candidate.stageId())
        && "OPERATOR".equals(candidate.role())).findFirst().orElseThrow(() -> conflict("UNIT_MIGRATION_TARGET_UNAVAILABLE"));
    return new StageReplica(run.operationId(), placementId, stageId, unit.replicaId(), initial.workerId(), initial.sessionId(),
        initial.sdkDigest(), command.commandId(), command.digest(), layout.digest(), StageReplica.State.READY);
  }

  private static boolean terminalMigration(UnitMigration entry) {
    return entry.state() == UnitMigration.State.CANCELLED || entry.state() == UnitMigration.State.SWITCHED;
  }

  private Assignment migrationSource(Row run, UnitMigration entry) {
    var owner = mapper.unitAssignment(run, entry.unitId());
    var required = entry.state() == UnitMigration.State.FROZEN ? Assignment.REVOKED : Assignment.ARMED;
    if (owner == null || !entry.stageId().equals(owner.stageId()) || entry.sourceEpoch() != owner.ownerEpoch()
        || !entry.sourceBranchId().equals(owner.commitBranchId()) || !entry.sourceSessionId().equals(owner.sessionId())
        || !required.equals(owner.state())) throw conflict("UNIT_MIGRATION_SOURCE_STALE");
    return owner;
  }

  private static <T> T migrationPayload(String json, Class<T> type) {
    return json == null ? null : WorkerPreparationCodec.read(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), type);
  }

  private static UnitMigration.CopyCursor migrationCursor(UnitMigration migration) {
    String evidence = migration.copiedEvidence();
    if (evidence == null) return new UnitMigration.CopyCursor(null, null, null);

    // 兼容早期联验记录。该格式只有确认回执，没有可在超时后重放的批次。
    var shape = migrationPayload(evidence, tools.jackson.databind.JsonNode.class);
    if (shape.has("commandId")) {
      return new UnitMigration.CopyCursor(migrationPayload(evidence, TimeUnitPreparation.Ready.class), null, null);
    }
    return migrationPayload(evidence, UnitMigration.CopyCursor.class);
  }

  @Override
  public StageReplica reserveStageReplica(Actor actor, Row original, String placementId, Identity stageId,
      WorkerPreparation.IdentityProof target) {
    new Identity(placementId);
    if (UnitMigration.INITIAL_PLACEMENT.equals(placementId)) throw conflict("STAGE_REPLICA_PLACEMENT_RESERVED");
    return advance(actor, original, run -> {
      var prior = mapper.stageReplica(run, placementId);
      if (prior != null) {
        if (!stageId.value().equals(prior.stageId()) || !target.equals(prior.workerIdentity())) {
          throw conflict("STAGE_REPLICA_REQUEST_CONFLICT");
        }
        return prior;
      }

      requireStagePlacementOpen(run);
      var initial = mapper.worker(run);
      if (initial == null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(initial.state())
          || !initial.sdkDigest().equals(target.sdkDigest())) {
        throw conflict("STAGE_REPLICA_WORKER_SDK_UNAVAILABLE");
      }
      if (initial.workerId().equals(target.workerId()) && initial.sessionId().equals(target.sessionId())) {
        throw conflict("STAGE_REPLICA_WORKER_ALREADY_PLACED");
      }
      var plan = ExecutionPlanCodec.read(run.spec().frozen());
      if (!InputProgress.usesPointTime(plan) && !StrictAsyncPlan.uses(plan)) {
        throw conflict("STAGE_REPLICA_PROFILE_UNSUPPORTED");
      }

      // 准备责任和审计同步提交。此处只绑定包、布局和目标会话，原 Unit 归属不变。
      var command = run.stageWorkerCommand(id(), target, stageId, mapper.references(run));
      var layout = InitialUnitPreparation.Layout.from(command);
      var replicaId = layout.units().get(0).replicaId();
      if (mapper.stageReplicaExists(run, replicaId)) throw conflict("STAGE_REPLICA_WORKER_ALREADY_PLACED");
      var replica = new StageReplica(run.operationId(), placementId, stageId.value(), replicaId, target.workerId(),
          target.sessionId(), target.sdkDigest(), command.commandId(), command.digest(), layout.digest(),
          StageReplica.State.PREPARING);
      changed(mapper.insertStageReplica(replica));
      audit(run, "STAGE_REPLICA_PREPARATION_ISSUED");
      return replica;
    });
  }

  @Override
  public StageReplica recordStageReplicaReady(Actor actor, Row original, String placementId, InitialUnitPreparation.Ready proof) {
    new Identity(placementId);
    return advance(actor, original, run -> {
      var replica = requiredStageReplica(run, placementId);
      if (!replica.commandId().equals(proof.commandId()) || !replica.sessionId().equals(proof.sessionId())
          || !replica.commandDigest().equals(proof.commandDigest()) || !replica.layoutDigest().equals(proof.layoutDigest())) {
        throw conflict("STAGE_REPLICA_PREPARATION_PROOF_MISMATCH");
      }
      if (replica.state() == StageReplica.State.READY) return replica;

      requireStagePlacementOpen(run);
      if (replica.state() != StageReplica.State.PREPARING) throw conflict("STAGE_REPLICA_PREPARATION_STALE");
      changed(mapper.stageReplicaReady(replica));
      audit(run, "STAGE_REPLICA_READY");
      return requiredStageReplica(run, placementId);
    });
  }

  @Override
  public StageReplica markStageReplicaDraining(Actor actor, Row original, String placementId) {
    new Identity(placementId);
    return advance(actor, original, run -> {
      var replica = requiredStageReplica(run, placementId);
      if (replica.state() == StageReplica.State.DRAINING || replica.state() == StageReplica.State.CLOSED) return replica;

      requireStagePlacementOpen(run);
      if (replica.state() != StageReplica.State.READY) throw conflict("STAGE_REPLICA_NOT_READY");
      if (mapper.replicaAcceptingMigration(replica)) throw conflict("STAGE_REPLICA_MIGRATION_PENDING");
      // 排空先禁止新迁入。已归属的 Unit 可执行至各自迁移切点，关闭仍需再次核对归属和原准备责任。
      changed(mapper.stageReplicaDraining(replica));
      audit(run, "STAGE_REPLICA_DRAINING");
      return requiredStageReplica(run, placementId);
    });
  }

  @Override
  public StageReplica beginStageReplicaDrain(Actor actor, Row original, String placementId) {
    new Identity(placementId);
    return advance(actor, original, run -> {
      var replica = requiredStageReplica(run, placementId);
      if (replica.state() == StageReplica.State.CLOSED) return replica;

      // 与迁移的归属变更持有同一运行锁。仍在该副本保管的 Unit 会阻止关闭。
      requireStageReplicaEmpty(run, replica);
      if (replica.state() == StageReplica.State.DRAINING) return replica;
      changed(mapper.stageReplicaDraining(replica));
      audit(run, "STAGE_REPLICA_DRAINING");
      return requiredStageReplica(run, placementId);
    });
  }

  @Override
  public StageReplica recordStageReplicaClosed(Actor actor, Row original, String placementId, WorkerPreparation.Receipt proof) {
    new Identity(placementId);
    return advance(actor, original, run -> {
      var replica = requiredStageReplica(run, placementId);
      if (!WorkerPreparation.Receipt.CLOSED.equals(proof.state()) || !run.runId().equals(proof.runId())
          || !replica.commandId().equals(proof.commandId()) || !replica.workerId().equals(proof.workerId())
          || !replica.sessionId().equals(proof.sessionId()) || !replica.commandDigest().equals(proof.commandDigest())) {
        throw conflict("STAGE_REPLICA_CLOSE_PROOF_MISMATCH");
      }
      if (replica.state() == StageReplica.State.CLOSED) return replica;
      if (replica.state() != StageReplica.State.DRAINING) throw conflict("STAGE_REPLICA_NOT_DRAINING");

      requireStageReplicaEmpty(run, replica);
      changed(mapper.stageReplicaClosed(replica));
      audit(run, "STAGE_REPLICA_CLOSED");
      return requiredStageReplica(run, placementId);
    });
  }

  private void requireStageReplicaEmpty(Row run, StageReplica replica) {
    var gate = mapper.gate(run);
    // 整体停止先关闭执行门，归属材料仍需保留供原 scope 恢复。单独缩容则必须先迁出全部 Unit。
    boolean stoppedForClosure = gate != null && (Gate.CLOSED.equals(gate.mode())
        || run.phase() == Phase.STOPPING && Gate.PAUSED.equals(gate.mode()));
    if (!stoppedForClosure && mapper.stageReplicaOwnsUnits(replica)) {
      throw conflict("STAGE_REPLICA_UNITS_STILL_ASSIGNED");
    }
    if (mapper.replicaMigrationTarget(replica)) throw conflict("STAGE_REPLICA_MIGRATION_PENDING");
  }

  private StageReplica requiredStageReplica(Row run, String placementId) {
    var replica = mapper.stageReplica(run, placementId);
    if (replica == null) throw new RunStartException("STAGE_REPLICA_NOT_FOUND", 404);
    return replica;
  }

  private void requireStagePlacementOpen(Row run) {
    var gate = mapper.gate(run);
    if (run.phase() != Phase.PREPARED || gate == null || !Gate.RUNNING.equals(gate.mode())) {
      throw conflict("STAGE_REPLICA_PLACEMENT_NOT_OPEN");
    }
  }

  @Override
  public WorkerCommand recordWorkerReady(Actor actor, Row original, WorkerPreparation.Receipt receipt) {
    return recordWorker(actor,original,receipt,Phase.PREPARED,WorkerPreparation.Receipt.OPERATORS_PREPARED,"WORKER_OPERATORS_PREPARED");
  }

  @Override
  public WorkerCommand recordWorkerClosed(Actor actor, Row original, WorkerPreparation.Receipt receipt) {
    return recordWorker(actor,original,receipt,Phase.ABORTING,WorkerPreparation.Receipt.CLOSED,"WORKER_PREPARATION_CLOSED");
  }

  private WorkerCommand recordWorker(Actor actor, Row original, WorkerPreparation.Receipt receipt, Phase required,
      String next, String event) {
    return advance(actor,original,current -> {
      var command = mapper.worker(current);
      if (command==null) throw conflict("WORKER_COMMAND_NOT_FOUND");
      receipt.require(command.wire(current,mapper.references(current)));
      boolean close=WorkerPreparation.Receipt.CLOSED.equals(next);
      boolean allowed=close ? closing(current.phase()) || current.phase()==Phase.FINISHED_HELD : current.phase()==required;
      if (next.equals(command.state())) {
        if (!allowed && !(close && (current.phase()==Phase.ABORTED || sampleTerminal(current.phase()))))
          throw conflict("WORKER_PREPARATION_STALE");
        return command;
      }
      if (!allowed || !next.equals(receipt.state()) || command.state().equals(WorkerPreparation.Receipt.CLOSED))
        throw conflict("WORKER_PREPARATION_STALE");
      changed(mapper.workerState(command,next));
      if (close && current.planPayload() != null && recoveryRecords != null
          && (isStrict(current) || InputProgress.usesPointTime(ExecutionPlanCodec.read(current.spec().frozen())))) {
        recoveryRecords.releaseTimeWorkerRetirement(current.operationId(), command.commandId(), command.sessionId());
      }
      audit(current,event);
      return mapper.worker(current);
    });
  }

  @Override
  public Row recordClosed(Actor actor, Row original, Reference reference) {
    return advance(actor, original, current -> {
      if (current.phase() == Phase.ABORTED || sampleTerminal(current.phase())) return current;
      if (!closing(current.phase()) && current.phase() != Phase.FINISHED_HELD) throw conflict("START_CLOSE_REQUIRED");
      requireWorkerClosed(current);
      if (current.planPayload() != null && recoveryRecords != null
          && (isStrict(current) || InputProgress.usesPointTime(ExecutionPlanCodec.read(current.spec().frozen())))
          && recoveryRecords.hasTimeWorkerRetirements(current.operationId())) {
        throw conflict("TIME_EXECUTION_WORKER_RELEASE_UNPROVEN");
      }
      var owned = reference(current, reference);
      if (owned.state() != ReferenceState.CLOSED) changed(mapper.referenceState(current, owned, ReferenceState.CLOSED));
      return current;
    });
  }

  @Override
  public Row finishAbort(Actor actor, Row original) {
    authorized(actor);
    // 和接纳沿用任务记录先于操作记录的锁顺序，避免取消与同任务新启动相互卡住。
    return transactions.execute(status -> {
      mapper.lockTask(actor, original.taskId());
      var current = sameOperation(original, owned(actor, mapper.lock(actor, original.requestId())));
      authorized(actor);
      if (current.phase() == Phase.ABORTED) return current;
      if (current.phase() != Phase.ABORTING || mapper.references(current).stream().anyMatch(ref -> ref.state() != ReferenceState.CLOSED))
        throw conflict("RUN_REFERENCE_RELEASE_PENDING");
      requireCapturedInputs(current);
      requireWorkerClosed(current);
      resume.releaseUnconsumed(current);
      changed(mapper.releaseTask(current));
      return phase(actor, current, Phase.ABORTED, current.reason(), "START_ABORTED");
    });
  }

  private <T> T advance(Actor actor, Row original, Function<Row, T> action) {
    return advance(null, actor, original, action);
  }

  private <T> T advance(String operation, Actor actor, Row original, Function<Row, T> action) {
    authorized(actor);
    var timing = operation == null ? null : RunAdvanceTiming.start(operation);
    try {
      var result = transactions.execute(status -> {
        if (timing != null) timing.beforeLock(status.isNewTransaction());
        var row = mapper.lock(actor, original.requestId());
        if (timing != null) timing.afterLock(row != null);

        try {
          var current = sameOperation(original, owned(actor, row));
          authorized(actor);
          return action.apply(current);
        } finally {
          if (timing != null) timing.afterBody();
        }
      });
      if (timing != null) timing.returnedNormally = true;
      return result;
    } finally {
      if (timing != null) timing.finish();
    }
  }

  private void requireWorkerClosed(Row row) {
    var command = mapper.worker(row);
    if (command!=null && !command.state().equals(WorkerPreparation.Receipt.CLOSED))
      throw conflict("WORKER_PREPARATION_CLOSE_PENDING");
  }

  private static boolean isStrict(Row row) {
    return row.planPayload()!=null && StrictAsyncPlan.uses(ExecutionPlanCodec.read(row.spec().frozen()));
  }

  private Reference reference(Row current, Reference proof) {
    return mapper.references(current).stream().filter(ref -> ref.referenceId().equals(proof.referenceId())
        && ref.operationId().equals(proof.operationId()) && ref.requestId().equals(proof.requestId())
        && ref.digest().equals(proof.digest())).findFirst().orElseThrow(() -> conflict("RUN_REFERENCE_MISMATCH"));
  }

  private Row phase(Actor actor, Row row, Phase phase, String reason, String event) {
    changed(mapper.phase(row, phase, reason));
    audit(row, event);
    return find(actor, row.requestId());
  }

  private Row replay(Actor actor, Row row, Command command) {
    authorized(actor);
    owned(actor, row);
    if (!row.command().equals(command) || mapper.sampleResume(row)!=null) throw conflict("START_REQUEST_CONFLICT");
    return row;
  }

  private void authorized(Actor actor) {
    authorized(actor.validUntilMillis());
  }

  private void authorized(long validUntilMillis) {
    if (clock.millis()>=validUntilMillis) throw new RunStartException("START_IDENTITY_EXPIRED",401);
  }

  private static Row owned(Actor actor, Row row) {
    if (row == null) throw new RunStartException("START_REQUEST_NOT_FOUND", 404);
    if (!row.serviceActor().equals(actor.serviceActor())) throw new RunStartException("START_HOLDER_MISMATCH", 403);
    return row;
  }

  private static Row sameOperation(Row proposed, Row current) {
    if (!proposed.operationId().equals(current.operationId()) || !proposed.taskId().equals(current.taskId()))
      throw conflict("START_OPERATION_MISMATCH");
    return current;
  }

  private void audit(Row row, String event) { changed(mapper.audit(id(), row, event)); }
  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
  private static void changed(int rows) {
    if (rows != 1) throw new IllegalStateException("START_ATOMIC_WRITE_FAILED");
  }
}
