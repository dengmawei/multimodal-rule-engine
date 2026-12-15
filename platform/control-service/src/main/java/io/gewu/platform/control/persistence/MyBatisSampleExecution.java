package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SampleExecution.*;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.StateDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 控制面单库事务。远程 Worker 只计算，门版本和提交分支决定候选结果是否可提交。 */
final class MyBatisSampleExecution {
  private final RunStartMapper mapper;
  private final MyBatisSampleIngress ingress;
  private final MyBatisSampleDelivery delivery;
  private final int captureMaxEffects;
  private final AppendEventJsonCodec codec=new AppendEventJsonCodec();

  MyBatisSampleExecution(RunStartMapper mapper,MyBatisSampleIngress ingress) {
    this(mapper,ingress,new MyBatisSampleDelivery(mapper,null),SampleExecution.MAX_CAPTURE_EFFECTS);
  }

  MyBatisSampleExecution(RunStartMapper mapper,MyBatisSampleIngress ingress,MyBatisSampleDelivery delivery,int captureMaxEffects) {
    if (captureMaxEffects<1 || captureMaxEffects>SampleExecution.MAX_CAPTURE_EFFECTS)
      throw new IllegalArgumentException("SAMPLE_CAPTURE_CAPACITY_RANGE");
    this.mapper=mapper;
    this.ingress=ingress;
    this.delivery=delivery;
    this.captureMaxEffects=captureMaxEffects;
  }

  void prepare(Row run,Snapshot authority,WorkerPreparation.Command command,InitialUnitPreparation.Ready readiness) {
    var gate=authority.gate();
    var layout=InitialUnitPreparation.Layout.from(command);
    readiness.require(command,layout);
    if (!gate.layoutDigest().equals(layout.digest())) throw conflict("SAMPLE_EXECUTION_AUTHORITY_STALE");
    var route=route(command.plan());
    var registered=ingress.ready(run);
    var sink=unit(authority,route.output().toStage().value());
    var stageId=route.stage().stageId().value();
    var owners=authority.assignments().stream().filter(item -> item.stageId().equals(stageId) && Assignment.ARMED.equals(item.state()))
        .map(Assignment::unitId).collect(java.util.stream.Collectors.toSet());
    var targets=registered.lanes().stream().map(lane -> lane.targetUnitId()).collect(java.util.stream.Collectors.toSet());
    if (!registered.source().gateDecisionId().equals(gate.decisionId())
        || !registered.source().layoutDigest().equals(gate.layoutDigest()) || !owners.equals(targets)
        || (!route.keyed() && registered.lanes().size()!=1)
        || (route.keyed() && mapper.sampleKeyRoutes(run).size()!=targets.size())
        || registered.lanes().stream().anyMatch(lane -> !lane.exchangeId().equals(route.input().exchangeId().value())))
      throw conflict("SAMPLE_EXECUTION_INGRESS_MISMATCH");
    var manifest=Objects.requireNonNull(mapper.sampleSource(run));
    var materials=mapper.sampleRecords(run);
    new SampleInput.Manifest(manifest,materials).receipt();
    if (materials.stream().anyMatch(record -> record.eventPayload().getBytes(StandardCharsets.UTF_8).length
        >SampleRound.MAX_EVENT_BYTES)) throw conflict("SAMPLE_ROUND_INPUT_LIMIT");
    var connector=route.sink().connector();
    delivery.bind(run,connector.profile().value());
    String stageTemplate=layout.units().stream().filter(item -> item.stageId().equals(stageId)).findFirst().orElseThrow().unitId();
    // 捕获句柄固定在本运行和该精确连接器。效果表、前驱帧与入口都在同一受控存储中可访问。
    updated(mapper.insertSampleExecution(new Binding(run.operationId(),gate.decisionId(),stageId,stageTemplate,
        sink.unitId(),connector.profile().value(),connector.descriptorDigest().value(),route.output().exchangeId().value())));
    updated(mapper.openSampleGate(gate));
  }

  Frame issue(Row run,Snapshot authority,WorkerCommand worker,int position,long observedMillis) {
    var binding=binding(run,authority);
    var existing=mapper.sampleFrame(run,position);
    if (existing!=null) { requireCurrentOrInherited(run,authority,binding,existing); return existing; }
    var discarded=mapper.discardedSampleFrame(run,position);
    boolean pausing=Gate.PAUSING.equals(authority.gate().mode());
    if (pausing && discarded==null) throw conflict("SAMPLE_PAUSE_ISSUED_FRAME_MISSING");
    String previous=genesis(run,authority,binding);
    if (position>1) {
      var before=mapper.sampleFrame(run,position-1);
      if (before==null || SampleExecution.ISSUED.equals(before.state())) throw conflict("SAMPLE_FRAME_PREVIOUS_REQUIRED");
      before.result();
      previous=before.prefixDigest();
    }
    var source=ingress.ready(run).source();
    // 排空和暂停接管重放只读取已有投递，来源在控制切点之后仍关闭。
    var accepted=pausing || Gate.DRAINING.equals(authority.gate().mode())
        ? ingress.receipt(run,position) : ingress.accept(run,source,position);
    var delivery=accepted.deliveries().get(0);
    var record=Objects.requireNonNull(mapper.sampleRecord(run,position));
    var owner=unit(authority,binding.stageId(),delivery.targetUnitId());
    var gate=authority.gate();
    if (accepted.deliveries().size()!=1 || !registeredWorker(worker,gate)) throw conflict("SAMPLE_FRAME_INBOX_MISMATCH");
    var planned=route(ExecutionPlanCodec.read(run.spec().frozen()));
    var state=planned.keyed() ? stateBasis(run,owner.unitId(),delivery,record) : null;
    if (state==null && delivery.unitSequence()!=position) throw conflict("SAMPLE_FRAME_INBOX_MISMATCH");
    if (discarded!=null) {
      var replaced=discarded.work();
      if (!replaced.eventDigest().equals(delivery.eventDigest()) || !replaced.deliveryId().equals(delivery.deliveryId())
          || !replaced.unitId().equals(delivery.targetUnitId())) throw conflict("SAMPLE_RECOVERY_INPUT_MISMATCH");
      observedMillis=replaced.observedMillis();
    }
    var work=new SampleRound.Work(gate.commandId(),gate.sessionId(),run.runId(),worker.commandDigest(),gate.layoutDigest(),
        owner.stageId(),owner.unitId(),owner.permitId(),owner.commitBranchId(),owner.ownerEpoch(),position,
        delivery.deliveryId(),delivery.eventDigest(),record.eventPayload(),observedMillis,state);
    var frame=new Frame(run.operationId(),position,work.digest(),WorkerPreparationCodec.write(work),previous,null,null,
        SampleExecution.ISSUED);
    updated(mapper.insertSampleFrame(frame));
    return frame;
  }

  Progress commit(Row run,Snapshot authority,SampleRound.Work work,SampleRound.Result result,CommitPermit permit) {
    var binding=binding(run,authority);
    fenced(authority,binding,work);
    var frame=frame(run,work.sequence());
    if (!work.equals(frame.work())) throw conflict("SAMPLE_FRAME_WORK_CHANGED");
    result.require(work);
    if (!SampleExecution.ISSUED.equals(frame.state())) {
      if (!frame.result().equals(result)) throw conflict("SAMPLE_FRAME_RESULT_CHANGED");
      return frame.progress();
    }
    permit.require(work,mapper.sampleCommitMillis());
    var contract=route(ExecutionPlanCodec.read(run.spec().frozen())).output().edge().contract();
    var ids=new HashSet<String>();
    for (String event : result.events()) {
      var decoded=codec.decode(event);
      codec.requireContract(decoded,contract);
      if (!ids.add(decoded.eventId().value())) throw conflict("SAMPLE_FRAME_OUTPUT_ID_DUPLICATE");
    }
    if (work.state()!=null) commitState(run,work,result);
    // 同一事务的末端写入再按数据库时钟裁决。授权在状态写入期间到期时，整轮事务回滚。
    int rows=mapper.commitSampleFrame(frame,SampleRound.framePrefix(frame.previousPrefix(),work,result),
        WorkerPreparationCodec.write(result),permit.deadlineMillis());
    if (rows!=1) {
      permit.require(work,mapper.sampleCommitMillis());
      updated(rows);
    }
    return frame(run,work.sequence()).progress();
  }

  Progress confirm(Row run,Snapshot authority,int position,String expectedWorkDigest) {
    var binding=binding(run,authority);
    var frame=frame(run,position);
    var recovery=mapper.activeSampleRecovery(run,authority.gate().commandId());
    if (expectedWorkDigest!=null && !expectedWorkDigest.equals(frame.workDigest()))
      throw conflict("SAMPLE_FRAME_EXPECTED_WORK_MISMATCH");
    if (inherited(recovery,frame) || inherited(mapper.sampleResume(run),frame)) return frame.progress();
    if (expectedWorkDigest==null && recovery!=null) throw conflict("SAMPLE_FRAME_EXPECTED_WORK_REQUIRED");
    fenced(authority,binding,frame.work());
    frame.result();
    String previous=genesis(run,authority,binding);
    if (position>1) {
      var before=frame(run,position-1);
      if (!confirmed(before)) throw conflict("SAMPLE_RECOVERY_PREVIOUS_REQUIRED");
      before.result();
      previous=before.prefixDigest();
    }
    if (!frame.previousPrefix().equals(previous)) throw conflict("SAMPLE_RECOVERY_PREFIX_MISMATCH");
    var receipt=ingress.receipt(run,position);
    var delivery=receipt.deliveries().get(0);
    if (receipt.deliveries().size()!=1 || !frame.work().deliveryId().equals(delivery.deliveryId())
        || !frame.work().eventDigest().equals(delivery.eventDigest())) throw conflict("SAMPLE_RECOVERY_INPUT_MISMATCH");
    if (frame.work().state()!=null) verifyStateMaterial(run,frame,delivery.unitSequence());
    if (!confirmed(frame)) {
      // R 与本帧确认在同一事务推进；后续即便帧丢失，R 也能证明曾受保护的责任。
      recordFrontier(run,frame);
      updated(mapper.advanceSampleFrame(frame,SampleExecution.CONFIRMED));
    }
    return frame(run,position).progress();
  }

  private void recordFrontier(Row run,Frame frame) {
    var prior=mapper.confirmedSampleFrontier(run);
    int expected=prior==null ? 1 : prior.sourcePosition()+1;
    if (frame.sourcePosition()!=expected || prior!=null && !prior.prefixDigest().equals(frame.previousPrefix()))
      throw conflict("SAMPLE_RECOVERY_CONFIRMED_FRONTIER_MISSING");
    var next=new ConfirmedFrontier(run.operationId(),frame.sourcePosition(),frame.prefixDigest());
    updated(prior==null ? mapper.insertConfirmedFrontier(next) : mapper.advanceConfirmedFrontier(prior,next));
  }

  Captured capture(Row run,Snapshot authority,int position) {
    var binding=binding(run,authority);
    var frame=frame(run,position);
    requireCurrentOrInherited(run,authority,binding,frame);
    if (!confirmed(frame)) throw conflict("SAMPLE_FRAME_RECOVERY_REQUIRED");
    var output=route(ExecutionPlanCodec.read(run.spec().frozen())).output();
    if (!output.exchangeId().value().equals(binding.outputExchangeId())
        || !unit(authority,output.toStage().value()).unitId().equals(binding.sinkUnitId()))
      throw conflict("SAMPLE_CAPTURE_AUTHORITY_STALE");
    if (position>1 && !SampleExecution.CAPTURED.equals(frame(run,position-1).state()))
      throw conflict("SAMPLE_CAPTURE_PREVIOUS_REQUIRED");
    if (!SampleExecution.CAPTURED.equals(frame.state())) {
      var events=frame.result().events();
      // 调用方持有原启动行锁。在写任一效果或交付责任前检查整帧，额度不足时保留可恢复帧。
      // 历史捕获的重试直接读原结果，原计划续跑已经将前缀投影到本次运行。
      if (!events.isEmpty() && captureMaxEffects<SampleExecution.MAX_CAPTURE_EFFECTS
          && mapper.capturedEffectCount(run)>captureMaxEffects-events.size())
        throw new RunStartException("SAMPLE_CAPTURE_CAPACITY_EXHAUSTED",429);
      int ordinal=0;
      for (String event : events) {
        var eventId=codec.decode(event).eventId().value();
        String effectId="effect-"+SampleRound.hash(String.join("\n","sample-effect-v1",run.runScope(),
            binding.outputExchangeId(),binding.sinkUnitId(),eventId)).substring(7);
        var effect=new Effect(run.operationId(),position,++ordinal,eventId,effectId,SampleRound.hash(event),event);
        updated(mapper.insertCaptureEffect(effect));
        delivery.capture(run,binding.sinkProfile(),effect);
      }
      updated(mapper.advanceSampleFrame(frame,SampleExecution.CAPTURED));
    }
    return captured(run,position);
  }

  Captured captured(Row run,int position) {
    var frame=frame(run,position);
    if (!SampleExecution.CAPTURED.equals(frame.state())) throw new RunStartException("SAMPLE_CAPTURE_NOT_FOUND",404);
    var outputs=frame.result().events();
    var effects=mapper.captureEffects(run,position);
    if (!outputs.equals(effects.stream().map(Effect::eventPayload).toList())
        || effects.stream().anyMatch(effect -> !SampleRound.hash(effect.eventPayload()).equals(effect.eventDigest())))
      throw new IllegalStateException("SAMPLE_CAPTURE_INTEGRITY_FAILED");
    return new Captured(frame.progress(),effects);
  }

  Frame frame(Row run,int position) {
    var frame=mapper.sampleFrame(run,position);
    if (frame==null) throw new RunStartException("SAMPLE_FRAME_NOT_FOUND",404);
    return frame;
  }

  private Binding binding(Row run,Snapshot authority) {
    var binding=mapper.sampleExecution(run);
    if (binding==null || !authority.gate().decisionId().equals(binding.gateDecisionId()))
      throw conflict("SAMPLE_EXECUTION_BINDING_MISSING");
    return binding;
  }

  private static void fenced(Snapshot authority,Binding binding,SampleRound.Work work) {
    var owner=unit(authority,binding.stageId(),work.unitId());
    var gate=authority.gate();
    if (!gate.runId().equals(work.runId()) || !gate.commandId().equals(work.commandId())
        || !gate.sessionId().equals(work.sessionId()) || !gate.layoutDigest().equals(work.layoutDigest())
        || !binding.stageId().equals(work.stageId()) || (work.state()==null && !binding.unitId().equals(work.unitId()))
        || !owner.permitId().equals(work.permitId()) || owner.ownerEpoch()!=work.ownerEpoch()
        || !owner.commitBranchId().equals(work.commitBranchId())) throw conflict("SAMPLE_EXECUTION_AUTHORITY_STALE");
  }

  private static boolean registeredWorker(WorkerCommand worker,Gate gate) {
    return worker!=null && gate.commandId().equals(worker.commandId()) && gate.sessionId().equals(worker.sessionId())
        && WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state());
  }

  private void requireCurrentOrInherited(Row run,Snapshot authority,Binding binding,Frame frame) {
    if (!inherited(mapper.activeSampleRecovery(run,authority.gate().commandId()),frame)
        && !inherited(mapper.sampleResume(run),frame))
      fenced(authority,binding,frame.work());
  }

  private static boolean inherited(SampleRecovery.Decision recovery,Frame frame) {
    return recovery!=null && frame.sourcePosition()<=recovery.protectedPosition() && confirmed(frame);
  }

  private static boolean inherited(SampleResume.Claim claim,Frame frame) {
    return claim!=null && claim.state()!=SampleResume.State.RELEASED
        && frame.sourcePosition()<=claim.confirmedPosition() && SampleExecution.CAPTURED.equals(frame.state());
  }

  private static Assignment unit(Snapshot authority,String stageId) {
    return authority.assignments().stream().filter(unit -> unit.stageId().equals(stageId) && Assignment.ARMED.equals(unit.state()))
        .findFirst().orElseThrow(() -> conflict("SAMPLE_EXECUTION_UNIT_NOT_ARMED"));
  }

  private static Assignment unit(Snapshot authority,String stageId,String unitId) {
    return authority.assignments().stream().filter(unit -> unit.stageId().equals(stageId) && unit.unitId().equals(unitId)
        && Assignment.ARMED.equals(unit.state())).findFirst().orElseThrow(() -> conflict("SAMPLE_EXECUTION_UNIT_NOT_ARMED"));
  }

  private String genesis(Row run,Snapshot authority,Binding binding) {
    var recovery=mapper.activeSampleRecovery(run,authority.gate().commandId());
    if (recovery!=null) return recovery.genesisPrefix();
    var resume=mapper.sampleResume(run);
    if (resume!=null) return resume.genesisPrefix();
    if (!mapper.sampleKeyRoutes(run).isEmpty())
      return SampleRound.hash(String.join("\n","sample-keyed-history-v1",run.runScope(),binding.stageId(),
          authority.gate().layoutDigest(),run.runSpecFingerprint()));
    return SampleRound.hash(String.join("\n","sample-frame-genesis-v1",run.runScope(),binding.unitId(),
        unit(authority,binding.stageId()).commitBranchId(),run.runSpecFingerprint()));
  }

  record RecoveryMaterial(String genesis,String prefix,int protectedPosition,int acceptedPosition,int tailFrames,
      List<StateHead> heads) {}

  RecoveryMaterial recoverable(Row run,Snapshot authority) {
    var binding=binding(run,authority);
    return inspectPrefix(run,genesis(run,authority,binding),authority,binding);
  }

  void requireRecoveryMaterial(Row run,SampleRecovery.Decision decision) {
    // 门处于围栏状态，所有合法写入暂停。再次验证已经固定的源材料和帧前缀。
    var material=inspectPrefix(run,decision.genesisPrefix(),null,null);
    if (material.acceptedPosition()!=decision.acceptedPosition() || material.protectedPosition()!=decision.protectedPosition()
        || !material.prefix().equals(decision.protectedPrefix()) || material.tailFrames()!=0)
      throw conflict("SAMPLE_RECOVERY_MATERIAL_CHANGED");
    if (!material.heads().equals(mapper.sampleStateHeads(run))) throw conflict("SAMPLE_RECOVERY_STATE_HEAD_CHANGED");
  }

  void verifyStoppedPrefix(Row run,SampleResume.Claim claim) {
    var material=inspectPrefix(run,claim.genesisPrefix(),null,null);
    if (material.protectedPosition()!=claim.confirmedPosition() || material.acceptedPosition()!=claim.confirmedPosition()
        || !material.prefix().equals(claim.confirmedPrefix()) || material.tailFrames()!=0
        || !material.heads().equals(mapper.sampleStateHeads(run))
        || mapper.capturedSampleCount(run)!=claim.confirmedPosition()) throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
  }

  private RecoveryMaterial inspectPrefix(Row run,String genesis,Snapshot authority,Binding binding) {
    var input=ingress.recoveryInput(run);
    var source=input.source();
    var frames=mapper.sampleFrames(run);
    if (frames.size()>source.acceptedPosition()) throw conflict("SAMPLE_RECOVERY_INPUT_MISMATCH");
    var heads=new TreeMap<String,StateHead>();
    String prefix=genesis;
    int protectedPosition=0;
    var inherited=authority==null ? null : mapper.activeSampleRecovery(run,authority.gate().commandId());
    var resume=mapper.sampleResume(run);
    for (int position=1;position<=source.acceptedPosition();position++) {
      var frame=position<=frames.size() ? frames.get(position-1) : null;
      if (frame!=null && frame.sourcePosition()!=position) throw conflict("SAMPLE_RECOVERY_FRAME_GAP");
      if (frame==null || !confirmed(frame)) {
        if (!mapper.captureEffects(run,position).isEmpty()) throw conflict("SAMPLE_RECOVERY_UNPROTECTED_EFFECT");
        continue;
      }
      if (position!=protectedPosition+1 || !prefix.equals(frame.previousPrefix()))
        throw conflict("SAMPLE_RECOVERY_PREFIX_MISMATCH");
      var delivery=input.deliveries().get(position-1);
      var work=frame.work();
      boolean inheritedRun=inherited(resume,frame);
      if ((!inheritedRun && !run.runId().equals(work.runId())) || !delivery.targetUnitId().equals(work.unitId())
          || !delivery.deliveryId().equals(work.deliveryId()) || !delivery.eventDigest().equals(work.eventDigest()))
        throw conflict("SAMPLE_RECOVERY_INPUT_MISMATCH");
      if (authority!=null && !inheritedRun && !inherited(inherited,frame)) fenced(authority,binding,work);
      var result=frame.result();
      if (work.state()!=null) {
        verifyStateMaterial(run,frame,delivery.unitSequence());
        heads.put(work.unitId(),new StateHead(run.operationId(),work.unitId(),work.state().keyDigest(),position,
            result.state().unitSequence()));
      }
      if (SampleExecution.CAPTURED.equals(frame.state())) captured(run,position);
      protectedPosition=position;
      prefix=frame.prefixDigest();
      // 跨运行前缀保持原工作信封和收据。只有完整前缀能越过旧运行身份的围栏。
      if (resume!=null && position==resume.confirmedPosition() && !prefix.equals(resume.confirmedPrefix()))
        throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
    }
    if (resume!=null && protectedPosition<resume.confirmedPosition()) throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
    var frontier=mapper.confirmedSampleFrontier(run);
    if (frontier==null ? protectedPosition!=0 :
        protectedPosition!=frontier.sourcePosition() || !prefix.equals(frontier.prefixDigest()))
      throw conflict("SAMPLE_RECOVERY_CONFIRMED_FRONTIER_MISSING");
    return new RecoveryMaterial(genesis,prefix,protectedPosition,source.acceptedPosition(),frames.size()-protectedPosition,
        List.copyOf(heads.values()));
  }

  void archiveTail(Row run,SampleRecovery.Decision decision,RecoveryMaterial material) {
    if (mapper.archiveSampleTail(decision)!=material.tailFrames() || mapper.removeSampleTail(decision)!=material.tailFrames())
      throw conflict("SAMPLE_RECOVERY_TAIL_CHANGED");
    // 状态头是提交帧的投影。恢复时只投影有效 R 以内的各设备最后一帧。
    mapper.resetSampleStateHeads(run);
    for (var head : material.heads()) updated(mapper.insertSampleStateHead(head));
  }

  private SampleState.Image stateBasis(Row run,String unitId,io.gewu.platform.control.domain.SampleIngress.Delivery delivery,
      SampleInput.StoredRecord record) {
    var keyRoute=mapper.sampleKeyRoutes(run).stream().filter(item -> item.unitId().equals(unitId)
        && item.laneId().equals(delivery.laneId())).findFirst().orElseThrow(() -> conflict("SAMPLE_KEY_ROUTE_NOT_REGISTERED"));
    var key=SampleState.key(keyRoute.keyDomain(),codec.decode(record.eventPayload()).entityKey());
    if (!key.equals(keyRoute.keyDigest())) throw conflict("SAMPLE_STATE_KEY_MISMATCH");
    var head=mapper.sampleStateHead(run,unitId);
    int previous=head==null ? 0 : head.sourcePosition();
    long priorSequence=head==null ? 0 : head.unitSequence();
    if (delivery.unitSequence()!=priorSequence+1 || (head!=null && !head.keyDigest().equals(key)))
      throw conflict("SAMPLE_STATE_PREDECESSOR_MISMATCH");
    Map<String,String> values=Map.of();
    if (previous>0) {
      var prior=frame(run,previous);
      var state=prior.result().state();
      if (state==null || !prior.work().unitId().equals(unitId) || !state.keyDigest().equals(key)
          || state.unitSequence()!=priorSequence) throw conflict("SAMPLE_STATE_HEAD_FRAME_MISMATCH");
      values=state.values();
    }
    return new SampleState.Image(keyRoute.keyDomain(),key,previous,delivery.unitSequence(),values);
  }

  private void commitState(Row run,SampleRound.Work work,SampleRound.Result result) {
    var input=work.state();
    var deliveries=ingress.receipt(run,work.sequence()).deliveries();
    if (deliveries.size()!=1 || !deliveries.get(0).deliveryId().equals(work.deliveryId())
        || !deliveries.get(0).targetUnitId().equals(work.unitId())
        || !input.equals(stateBasis(run,work.unitId(),deliveries.get(0),mapper.sampleRecord(run,work.sequence()))))
      throw conflict("SAMPLE_STATE_PREDECESSOR_MISMATCH");
    SampleState.requireValues(stateDeclarations(run,work.stageId()),result.state());
    var head=mapper.sampleStateHead(run,work.unitId());
    // 版本头与含完整状态和输出的帧在同一事务推进；失败候选不写投影。
    if (head==null) updated(mapper.insertSampleStateHead(new StateHead(run.operationId(),work.unitId(),input.keyDigest(),
        work.sequence(),input.unitSequence())));
    else updated(mapper.advanceSampleStateHead(head,work.sequence(),input.unitSequence()));
  }

  private void verifyStateMaterial(Row run,Frame frame,long inboxSequence) {
    var work=frame.work();
    var input=work.state();
    if (input.unitSequence()!=inboxSequence) throw conflict("SAMPLE_STATE_RECOVERY_CURSOR_MISMATCH");
    var before=input.previousPosition()==0 ? null : frame(run,input.previousPosition());
    if (before==null) {
      if (!input.values().isEmpty() || input.unitSequence()!=1) throw conflict("SAMPLE_STATE_RECOVERY_BASIS_MISMATCH");
    } else {
      var prior=before.result().state();
      if (!confirmed(before) || prior==null || !before.work().unitId().equals(work.unitId())
          || !prior.keyDigest().equals(input.keyDigest()) || prior.unitSequence()+1!=input.unitSequence()
          || !prior.values().equals(input.values())) throw conflict("SAMPLE_STATE_RECOVERY_BASIS_MISMATCH");
    }
    SampleState.requireValues(stateDeclarations(run,work.stageId()),frame.result().state());
  }

  private Map<String,StateDescriptor> stateDeclarations(Row run,String stage) {
    var plan=ExecutionPlanCodec.read(run.spec().frozen());
    var route=route(plan);
    if (!route.keyed() || !route.stage().stageId().value().equals(stage)) throw conflict("SAMPLE_STATE_ROUTE_MISMATCH");
    var declarations=new HashMap<String,StateDescriptor>();
    plan.nodes().stream().filter(node -> node.resolved().nodeId().equals(route.stage().nodeIds().get(0))).findFirst()
        .orElseThrow().resolved().stateDescriptors().forEach(descriptor -> declarations.put(descriptor.stateName(),descriptor));
    return declarations;
  }

  private static boolean confirmed(Frame frame) {
    return Set.of(SampleExecution.CONFIRMED,SampleExecution.CAPTURED).contains(frame.state());
  }

  private static SampleRound.Route route(ExecutionPlan plan) {
    try { return SampleRound.Route.from(plan); }
    catch (IllegalArgumentException unsupported) { throw conflict("SAMPLE_EXECUTION_ROUTE_UNSUPPORTED"); }
  }

  private static void updated(int rows) {
    if (rows!=1) throw new IllegalStateException("SAMPLE_EXECUTION_CONDITIONAL_WRITE_FAILED");
  }

  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
}
