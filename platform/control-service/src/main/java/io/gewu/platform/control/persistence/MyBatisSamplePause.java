package io.gewu.platform.control.persistence;

import static io.gewu.platform.control.domain.RunStart.Phase.PREPARED;

import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SamplePause.Decision;
import io.gewu.platform.control.domain.SamplePause.Phase;
import io.gewu.platform.control.domain.SamplePause.Progress;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.UUID;

/** 运行行锁串行化暂停边界、帧落盘和恢复放行。Worker 调用始终由协调器在锁外执行。 */
final class MyBatisSamplePause {
  private final RunStartMapper mapper;
  private final MyBatisSampleExecution execution;

  MyBatisSamplePause(RunStartMapper mapper,MyBatisSampleExecution execution) {
    this.mapper=mapper;
    this.execution=execution;
  }

  Decision active(Row run,Gate gate) {
    var decision=mapper.activeSamplePause(run);
    if (decision==null) throw conflict("SAMPLE_PAUSE_ACTIVE_PROOF_MISSING");
    requireCurrentGate(run,decision,gate);
    return decision;
  }

  Progress begin(Row run,String pauseId,long expectedRevision) {
    var prior=mapper.samplePause(run,pauseId);
    if (prior!=null) {
      if (prior.expectedGateRevision()!=expectedRevision) throw conflict("SAMPLE_PAUSE_REQUEST_CONFLICT");
      return progress(run,prior);
    }
    var gate=mapper.gate(run);
    if (run.phase()!=PREPARED || gate==null || !Gate.RUNNING.equals(gate.mode()))
      throw conflict("SAMPLE_PAUSE_RUN_NOT_RUNNING");
    if (gate.revision()!=expectedRevision) throw conflict("SAMPLE_PAUSE_GATE_REVISION_MISMATCH");
    var material=execution.recoverable(run,snapshot(run,gate));
    // 准入位置与已经开始的轮次分别固定。已接管但未开始的输入保持在原入箱。
    var decision=new Decision(run.operationId(),pauseId,expectedRevision,material.acceptedPosition(),
        material.protectedPosition()+material.tailFrames(),material.protectedPosition(),material.prefix(),Phase.PAUSING);
    changed(mapper.insertSamplePause(decision));
    changed(mapper.changeSamplePauseGate(gate,Gate.PAUSING));
    audit(run,"SAMPLE_PAUSE_REQUESTED");
    return decision.progress();
  }

  Progress read(Row run,String id) { return progress(run,require(run,id)); }

  Progress settle(Row run,String id) {
    var decision=require(run,id);
    if (decision.phase()!=Phase.PAUSING) return decision.progress();
    var gate=mapper.gate(run);
    if (gate!=null && Gate.RECOVERING.equals(gate.mode())) return progress(run,decision);
    requireCurrentGate(run,decision,gate);
    var material=execution.recoverable(run,snapshot(run,gate));
    requireCut(decision,material);
    if (material.protectedPosition()<decision.issuedPosition()) return progress(run,decision);
    requireStateHeads(run,material);
    transition(run,decision,Phase.PAUSED,material.protectedPosition(),material.prefix());
    changed(mapper.changeSamplePauseGate(gate,Gate.PAUSED));
    audit(run,"SAMPLE_PAUSED");
    return require(run,id).progress();
  }

  Progress resume(Row run,String id,WorkerPreparation.Receipt receipt,InitialUnitPreparation.Ready readiness) {
    var decision=require(run,id);
    if (decision.phase()==Phase.RESUMED) return decision.progress();
    if (decision.phase()!=Phase.PAUSED) throw conflict("SAMPLE_PAUSE_NOT_RESUMABLE");
    var gate=mapper.gate(run);
    requireCurrentGate(run,decision,gate);
    var worker=mapper.worker(run);
    if (worker==null || !worker.commandId().equals(gate.commandId()) || !worker.sessionId().equals(gate.sessionId())
        || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state())
        || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state())) throw conflict("SAMPLE_PAUSE_WORKER_NOT_READY");
    var refs=mapper.references(run);
    if (refs.isEmpty() || refs.stream().anyMatch(row -> row.state()!=ReferenceState.ACQUIRED))
      throw conflict("RUN_REFERENCES_PENDING");
    var command=worker.wire(run,refs);
    var layout=InitialUnitPreparation.Layout.from(command);
    receipt.require(command);
    readiness.require(command,layout);
    if (!layout.digest().equals(gate.layoutDigest())) throw conflict("SAMPLE_PAUSE_AUTHORITY_CHANGED");
    var material=execution.recoverable(run,snapshot(run,gate));
    requireCut(decision,material);
    if (material.protectedPosition()!=decision.issuedPosition() || !material.prefix().equals(decision.confirmedPrefix()))
      throw conflict("SAMPLE_PAUSE_CONFIRMED_PREFIX_CHANGED");
    requireStateHeads(run,material);
    // 只有同一准备命令与拓扑的有效回执才能用原授权放行，续跑不构造新算子。
    transition(run,decision,Phase.RESUMED,material.protectedPosition(),material.prefix());
    changed(mapper.changeSamplePauseGate(gate,Gate.RUNNING));
    audit(run,"SAMPLE_PAUSE_RESUMED");
    return require(run,id).progress();
  }

  void supersede(Row run,Gate gate) {
    var decision=active(run,gate);
    var progress=progress(run,decision);
    transition(run,decision,Phase.SUPERSEDED,progress.confirmedPosition(),progress.confirmedPrefix());
    audit(run,"SAMPLE_PAUSE_SUPERSEDED_BY_STOP");
  }

  private Progress progress(Row run,Decision decision) {
    if (decision.phase()!=Phase.PAUSING) return decision.progress();
    var frontier=mapper.confirmedSampleFrontier(run);
    if (frontier==null) {
      if (decision.confirmedPosition()!=0) throw conflict("SAMPLE_PAUSE_CONFIRMED_PREFIX_CHANGED");
      return decision.progress();
    }
    if (frontier.sourcePosition()<decision.confirmedPosition() || frontier.sourcePosition()>decision.issuedPosition()
        || frontier.sourcePosition()==decision.confirmedPosition() && !frontier.prefixDigest().equals(decision.confirmedPrefix()))
      throw conflict("SAMPLE_PAUSE_CONFIRMED_PREFIX_CHANGED");
    return decision.progress(frontier.sourcePosition(),frontier.prefixDigest());
  }

  private Decision require(Row run,String id) {
    var decision=mapper.samplePause(run,id);
    if (decision==null) throw new RunStartException("SAMPLE_PAUSE_NOT_FOUND",404);
    return decision;
  }

  private void requireCurrentGate(Row run,Decision decision,Gate gate) {
    if (gate==null || !decision.phase().name().equals(gate.mode()))
      throw conflict("SAMPLE_PAUSE_AUTHORITY_CHANGED");
    int step=decision.phase()==Phase.PAUSING ? 1 : 2;
    if (gate.revision()==decision.expectedGateRevision()+step) return;
    // 接管推进门代次但不修改原暂停请求的幂等身份。只接受当前命令携带的同一暂停证明。
    var recovery=mapper.activeSampleRecovery(run,gate.commandId());
    var frozen=recovery==null ? null : MyBatisSampleRecovery.priorAuthority(recovery).pause();
    if (frozen==null || !decision.pauseId().equals(frozen.pauseId())
        || decision.expectedGateRevision()!=frozen.expectedGateRevision()
        || decision.acceptedPosition()!=frozen.acceptedPosition() || decision.issuedPosition()!=frozen.issuedPosition())
      throw conflict("SAMPLE_PAUSE_AUTHORITY_CHANGED");
    boolean settledAfterRecovery=decision.phase()==Phase.PAUSED && frozen.phase()==Phase.PAUSING;
    if ((!settledAfterRecovery && !decision.equals(frozen))
        || gate.revision()!=recovery.expectedGateRevision()+(settledAfterRecovery ? 3 : 2))
      throw conflict("SAMPLE_PAUSE_AUTHORITY_CHANGED");
  }

  private static void requireCut(Decision decision,MyBatisSampleExecution.RecoveryMaterial material) {
    if (material.acceptedPosition()!=decision.acceptedPosition()
        || material.protectedPosition()+material.tailFrames()>decision.issuedPosition())
      throw conflict("SAMPLE_PAUSE_BOUNDARY_CHANGED");
  }

  private void requireStateHeads(Row run,MyBatisSampleExecution.RecoveryMaterial material) {
    if (!material.heads().equals(mapper.sampleStateHeads(run))) throw conflict("SAMPLE_PAUSE_STATE_HEAD_CHANGED");
  }

  private Snapshot snapshot(Row run,Gate gate) {
    var assignments=mapper.assignments(run);
    if (assignments.isEmpty() || assignments.stream().anyMatch(unit -> !Assignment.ARMED.equals(unit.state())
        || !gate.workerId().equals(unit.workerId()) || !gate.sessionId().equals(unit.sessionId())))
      throw conflict("SAMPLE_PAUSE_AUTHORITY_CHANGED");
    return new Snapshot(gate,assignments);
  }

  private void transition(Row run,Decision prior,Phase next,int confirmedPosition,String prefix) {
    changed(mapper.samplePausePhase(run,prior,next,confirmedPosition,prefix));
  }

  private void audit(Row run,String event) { changed(mapper.audit(UUID.randomUUID().toString(),run,event)); }

  private static void changed(int count) {
    if (count!=1) throw conflict("SAMPLE_PAUSE_CONDITIONAL_WRITE_FAILED");
  }

  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
}
