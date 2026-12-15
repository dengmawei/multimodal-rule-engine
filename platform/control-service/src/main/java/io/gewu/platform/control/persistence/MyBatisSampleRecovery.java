package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Reference;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 调用者持有原运行行锁。外部准备与本类的授权事务相互独立。 */
final class MyBatisSampleRecovery {
  private final RunStartMapper mapper;
  private final MyBatisSampleExecution execution;
  private final MyBatisSamplePause pauses;

  MyBatisSampleRecovery(RunStartMapper mapper,MyBatisSampleExecution execution,MyBatisSamplePause pauses) {
    this.mapper=mapper;
    this.execution=execution;
    this.pauses=pauses;
  }

  SampleRecovery.Decision require(Row run,String id) {
    var decision=mapper.sampleRecovery(run,id);
    if (decision==null) throw new RunStartException("SAMPLE_RECOVERY_NOT_FOUND",404);
    return decision;
  }

  SampleRecovery.Decision begin(Row run,String recoveryId,long expectedRevision,WorkerPreparation.IdentityProof target) {
    var existing=mapper.sampleRecovery(run,recoveryId);
    if (existing!=null) {
      if (existing.expectedGateRevision()!=expectedRevision) throw conflict("SAMPLE_RECOVERY_REQUEST_CONFLICT");
      return existing;
    }
    var gate=mapper.gate(run);
    if (run.phase()!=Phase.PREPARED || gate==null || (!recoverableMode(gate.mode()) && !Gate.RECOVERING.equals(gate.mode())))
      throw conflict("SAMPLE_RECOVERY_RUN_NOT_RUNNING");
    if (expectedRevision!=gate.revision()) throw conflict("SAMPLE_RECOVERY_GATE_REVISION_MISMATCH");
    if (Gate.RECOVERING.equals(gate.mode())) return replaceCandidate(run,recoveryId,gate,target);
    var termination=termination(run,gate.mode());
    var pause=pausedMode(gate.mode()) ? pauses.active(run,gate) : null;
    var old=priorWorker(run,gate);
    if (old.sessionId().equals(target.sessionId())) throw conflict("SAMPLE_RECOVERY_REPLACEMENT_REQUIRED");
    if (!old.sdkDigest().equals(target.sdkDigest())) throw conflict("SAMPLE_RECOVERY_SDK_MISMATCH");
    var refs=references(run);
    var prior=new Snapshot(gate,mapper.assignments(run));
    if (prior.assignments().isEmpty() || prior.assignments().stream().anyMatch(unit -> !Assignment.ARMED.equals(unit.state())
        || !gate.sessionId().equals(unit.sessionId()))) throw conflict("SAMPLE_RECOVERY_ORIGINAL_OWNER_MISSING");
    var material=execution.recoverable(run,prior);
    requireCutoff(termination,material.acceptedPosition());
    if (pause!=null && material.protectedPosition()+material.tailFrames()>pause.issuedPosition())
      throw conflict("SAMPLE_RECOVERY_PAUSE_CHANGED");
    var command=run.workerCommand(id(),target.workerId(),target.sessionId(),refs,
        new WorkerPreparation.RecoveryPoint(material.protectedPosition(),material.prefix()));
    var tail=new TailArchive(recoveryId,material.protectedPosition()+material.tailFrames());
    var decision=new SampleRecovery.Decision(run.operationId(),recoveryId,expectedRevision,old.commandId(),old.sessionId(),
        WorkerPreparationCodec.write(new PriorAuthority(prior,old,termination,pause,tail,null)),command.commandId(),target.workerId(),
        target.sessionId(),target.sdkDigest(),command.digest(),material.genesis(),material.protectedPosition(),material.prefix(),
        material.acceptedPosition(),SampleRecovery.FENCED);
    // 先在同一事务关闭旧权，再替换状态投影和归档未确认轮次；保留所有已接管输入。
    changed(mapper.insertSampleRecovery(decision));
    changed(mapper.fenceSampleGate(gate));
    if (mapper.revokeAssignments(run)!=prior.assignments().size()) throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
    execution.archiveTail(run,decision,material);
    requireTail(decision,tail);
    requirePauseBoundary(decision,pause,recoveryId);
    changed(mapper.audit(id(),run,"SAMPLE_RECOVERY_FENCED"));
    return decision;
  }

  private SampleRecovery.Decision replaceCandidate(Row run,String recoveryId,Gate gate,WorkerPreparation.IdentityProof target) {
    var current=mapper.fencedSampleRecovery(run,gate.revision()-1);
    if (current==null) throw conflict("SAMPLE_RECOVERY_CANDIDATE_MISSING");
    requireFencedGate(run,current,gate);
    var prior=priorWorker(run,gate);
    var proof=priorAuthority(current);
    restoredMode(run,current,gate,prior,proof);
    if (!prior.sdkDigest().equals(target.sdkDigest())) throw conflict("SAMPLE_RECOVERY_SDK_MISMATCH");
    if (prior.sessionId().equals(target.sessionId()) || mapper.recoverySessionUsed(run,proof.authority().gate().revision(),target.sessionId())>0)
      throw conflict("SAMPLE_RECOVERY_REPLACEMENT_REQUIRED");
    var refs=references(run);
    execution.requireRecoveryMaterial(run,current);
    requireRevoked(run,proof.authority().assignments());

    var command=run.workerCommand(id(),target.workerId(),target.sessionId(),refs,
        new WorkerPreparation.RecoveryPoint(current.protectedPosition(),current.protectedPrefix()));
    var replacement=new SampleRecovery.Decision(run.operationId(),recoveryId,gate.revision(),current.priorCommandId(),
        current.priorSessionId(),WorkerPreparationCodec.write(proof.nextCandidate(current.recoveryId())),command.commandId(),
        target.workerId(),target.sessionId(),target.sdkDigest(),command.digest(),current.genesisPrefix(),current.protectedPosition(),
        current.protectedPrefix(),current.acceptedPosition(),SampleRecovery.FENCED);
    // 一个事务换候选并推进关闭门代次。旧候选从未持有 Unit，不重新撤权、归档或修改已接管前缀。
    changed(mapper.supersedeSampleRecovery(current));
    changed(mapper.insertSampleRecovery(replacement));
    changed(mapper.fenceSampleGate(gate));
    changed(mapper.audit(id(),run,"SAMPLE_RECOVERY_CANDIDATE_REPLACED"));
    return replacement;
  }

  SampleRecovery.Decision activate(Row run,String recoveryId,WorkerPreparation.Receipt receipt,InitialUnitPreparation.Ready ready) {
    var decision=require(run,recoveryId);
    if (!decision.pending()) return decision;
    var gate=mapper.gate(run);
    requireFencedGate(run,decision,gate);
    var prior=priorWorker(run,gate);
    var proof=priorAuthority(decision);
    String restoredMode=restoredMode(run,decision,gate,prior,proof);
    var refs=references(run);
    var assignments=requireRevoked(run,proof.authority().assignments());
    var target=decision.candidate();
    var wire=target.wire(run,refs);
    var layout=InitialUnitPreparation.Layout.from(wire);
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state()))
      throw conflict("SAMPLE_RECOVERY_WORKER_NOT_READY");
    receipt.require(wire);
    ready.require(wire,layout);
    execution.requireRecoveryMaterial(run,decision);

    var source=mapper.ingressSource(run);
    if (source==null || !gate.decisionId().equals(source.gateDecisionId()) || !gate.layoutDigest().equals(source.layoutDigest()))
      throw conflict("SAMPLE_RECOVERY_SOURCE_CHANGED");
    var byStage=layout.units().stream().collect(Collectors.toMap(InitialUnitPreparation.Unit::stageId,Function.identity()));
    for (var unit : assignments) {
      var placement=byStage.get(unit.stageId());
      if (placement==null) throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
      changed(mapper.rearmAssignment(unit,new Assignment(run.operationId(),unit.stageId(),unit.unitId(),placement.replicaId(),
          target.workerId(),target.sessionId(),id(),Math.incrementExact(unit.ownerEpoch()),
          Math.incrementExact(unit.assignmentRevision()),id(),Assignment.ARMED)));
    }
    // 暂停和排空恢复原门，仍按各自切点约束新 Worker；接管本身不会重新打开来源。
    // Unit 与投递身份保持稳定，副本、许可和提交分支重新授予，旧帧仍保存在原恢复决定中。
    changed(mapper.rebindSampleSource(source,layout.digest()));
    changed(mapper.replaceWorker(prior,target));
    changed(mapper.activateRecoveredGate(gate,target,layout.digest(),restoredMode));
    changed(mapper.activateSampleRecovery(decision));
    changed(mapper.audit(id(),run,"SAMPLE_RECOVERY_ACTIVATED"));
    return require(run,recoveryId);
  }

  private String restoredMode(Row run,SampleRecovery.Decision decision,Gate gate,WorkerCommand prior,PriorAuthority proof) {
    var frozen=proof.authority().gate();
    String mode=frozen.mode();
    var original=new Gate(gate.operationId(),gate.runId(),gate.runScope(),gate.decisionId(),gate.commandId(),
        gate.workerId(),gate.sessionId(),gate.layoutDigest(),mode,frozen.revision());
    if (!recoverableMode(mode) || !original.equals(frozen) || !prior.equals(proof.workerCommand()))
      throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
    requirePredecessor(run,decision,proof);
    var currentTermination=termination(run,mode);
    if (!Objects.equals(proof.termination(),currentTermination))
      throw conflict("SAMPLE_RECOVERY_TERMINATION_CHANGED");
    requireCutoff(currentTermination,decision.acceptedPosition());
    if (pausedMode(mode)!=(proof.pause()!=null) || (proof.pause()!=null
        && (!mode.equals(proof.pause().phase().name()) || !proof.pause().equals(mapper.activeSamplePause(run)))))
      throw conflict("SAMPLE_RECOVERY_PAUSE_CHANGED");
    requireTail(decision,proof.tail());
    requirePauseBoundary(decision,proof.pause(),proof.tail()==null ? decision.recoveryId() : proof.tail().recoveryId());
    return mode;
  }

  private void requirePredecessor(Row run,SampleRecovery.Decision decision,PriorAuthority proof) {
    if (proof.previousRecoveryId()==null) {
      if (proof.authority().gate().revision()!=decision.expectedGateRevision())
        throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
      return;
    }
    var previous=mapper.sampleRecovery(run,proof.previousRecoveryId());
    if (previous==null || !SampleRecovery.SUPERSEDED.equals(previous.state())
        || decision.expectedGateRevision()!=previous.expectedGateRevision()+1
        || decision.protectedPosition()!=previous.protectedPosition() || decision.acceptedPosition()!=previous.acceptedPosition()
        || !decision.protectedPrefix().equals(previous.protectedPrefix()) || !decision.genesisPrefix().equals(previous.genesisPrefix())
        || !proof.equals(priorAuthority(previous).nextCandidate(previous.recoveryId())))
      throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
  }

  private void requireTail(SampleRecovery.Decision decision,TailArchive tail) {
    if (tail==null || tail.throughPosition()==null) return;
    int count=tail.throughPosition()-decision.protectedPosition();
    if (count<0 || tail.throughPosition()>decision.acceptedPosition() || (count>0 &&
        mapper.archivedRecoveryPositions(decision,tail.recoveryId(),tail.throughPosition())!=count))
      throw conflict("SAMPLE_RECOVERY_TAIL_CHANGED");
  }

  private void requirePauseBoundary(SampleRecovery.Decision decision,SamplePause.Decision pause,String archiveId) {
    if (pause==null) return;
    int protectedPosition=decision.protectedPosition();
    if (pause.acceptedPosition()!=decision.acceptedPosition() || protectedPosition<pause.confirmedPosition()
        || protectedPosition>pause.issuedPosition() || (protectedPosition==pause.confirmedPosition()
        && !Objects.equals(decision.protectedPrefix(),pause.confirmedPrefix())))
      throw conflict("SAMPLE_RECOVERY_PAUSE_CHANGED");
    int missing=pause.issuedPosition()-protectedPosition;
    // PAUSING 原来已发出的工作必须有归档，重发沿用原入箱和业务观测时间。
    if (missing>0 && (pause.phase()==SamplePause.Phase.PAUSED
        || mapper.archivedPausePositions(decision,archiveId,pause.issuedPosition())!=missing))
      throw conflict("SAMPLE_RECOVERY_PAUSE_FRAME_MISSING");
  }

  private void requireFencedGate(Row run,SampleRecovery.Decision decision,Gate gate) {
    if (run.phase()!=Phase.PREPARED || gate==null || !Gate.RECOVERING.equals(gate.mode())
        || gate.revision()!=decision.expectedGateRevision()+1 || !gate.commandId().equals(decision.priorCommandId())
        || !gate.sessionId().equals(decision.priorSessionId())) throw conflict("SAMPLE_RECOVERY_AUTHORITY_CHANGED");
  }

  private WorkerCommand priorWorker(Row run,Gate gate) {
    var prior=mapper.worker(run);
    if (prior==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(prior.state())
        || !prior.commandId().equals(gate.commandId()) || !prior.sessionId().equals(gate.sessionId()))
      throw conflict("SAMPLE_RECOVERY_ORIGINAL_OWNER_MISSING");
    return prior;
  }

  private List<Reference> references(Row run) {
    var refs=mapper.references(run);
    if (refs.isEmpty() || refs.stream().anyMatch(ref -> ref.state()!=ReferenceState.ACQUIRED))
      throw conflict("RUN_REFERENCES_PENDING");
    return refs;
  }

  private List<Assignment> requireRevoked(Row run,List<Assignment> original) {
    // 围栏事务只变更状态与修订。核对所有 Unit 的完整旧权和撤权修订，避免仅凭 REVOKED 标签重新授予。
    var expected=original.stream().map(unit -> new Assignment(unit.operationId(),unit.stageId(),unit.unitId(),unit.replicaId(),
        unit.workerId(),unit.sessionId(),unit.permitId(),unit.ownerEpoch(),Math.incrementExact(unit.assignmentRevision()),
        unit.commitBranchId(),Assignment.REVOKED)).toList();
    var actual=mapper.assignments(run);
    if (expected.isEmpty() || !expected.equals(actual)) throw conflict("SAMPLE_RECOVERY_REVOCATION_PROOF_MISSING");
    return actual;
  }

  private SampleTermination.Decision termination(Row run,String mode) {
    var termination=mapper.sampleTermination(run);
    if (Gate.DRAINING.equals(mode)!=(termination!=null))
      throw conflict("SAMPLE_RECOVERY_TERMINATION_CHANGED");
    return termination;
  }

  private static void requireCutoff(SampleTermination.Decision termination,int acceptedPosition) {
    if (termination!=null && termination.cutoff()!=acceptedPosition)
      throw conflict("SAMPLE_RECOVERY_TERMINATION_CHANGED");
  }

  private static boolean recoverableMode(String mode) {
    return Gate.RUNNING.equals(mode) || Gate.DRAINING.equals(mode) || pausedMode(mode);
  }

  private static boolean pausedMode(String mode) { return Gate.PAUSING.equals(mode) || Gate.PAUSED.equals(mode); }

  static PriorAuthority priorAuthority(SampleRecovery.Decision decision) {
    return WorkerPreparationCodec.read(decision.priorAuthority().getBytes(StandardCharsets.UTF_8),PriorAuthority.class);
  }

  // 既有接管快照没有暂停决定，兼容读取旧 RUNNING 和 DRAINING 记录。
  record PriorAuthority(Snapshot authority,WorkerCommand workerCommand,SampleTermination.Decision termination,
      SamplePause.Decision pause,TailArchive tail,String previousRecoveryId) {
    PriorAuthority nextCandidate(String previousId) {
      return new PriorAuthority(authority,workerCommand,termination,pause,
          tail==null ? new TailArchive(previousId,null) : tail,previousId);
    }
  }

  record TailArchive(String recoveryId,Integer throughPosition) {}

  private static void changed(int count) {
    if (count!=1) throw conflict("SAMPLE_RECOVERY_CONDITIONAL_WRITE_FAILED");
  }

  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
}
