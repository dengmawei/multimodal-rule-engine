package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Reference;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.TimeRecovery.*;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 所有操作由原运行行锁串行化。锁外准备的 Worker 只有候选身份，激活事务才授予执行权。 */
final class MyBatisTimeRecovery {
  private final RunStartMapper runs;
  private final TimeExecutionMapper records;
  private final MyBatisTimeExecution execution;
  private final MyBatisStrictAsync async;

  MyBatisTimeRecovery(RunStartMapper runs, MyBatisTimeExecution execution) {
    this(runs,execution.persistence(),execution,null);
  }

  MyBatisTimeRecovery(RunStartMapper runs, TimeExecutionMapper records, MyBatisTimeExecution execution,
      MyBatisStrictAsync async) {
    this.runs = runs;
    this.records = records;
    this.execution = execution;
    this.async = async;
  }

  Reply begin(Row run, Request request, WorkerPreparation.IdentityProof target) {
    requireTime(run);
    var priorDecision = records.timeRecovery(run.operationId(), request.recoveryId());
    if (priorDecision != null) {
      if (request.expectedGateRevision() != priorDecision.expectedGateRevision()
          || (request.resumeRunSpecFingerprint() != null) != basis(priorDecision).resumeStopped()
          || (request.resumeRunSpecFingerprint() != null && !request.resumeRunSpecFingerprint().equals(run.runSpecFingerprint()))) {
        throw conflict("TIME_RECOVERY_REQUEST_CONFLICT");
      }
      return reply(run, priorDecision);
    }
    if (target == null) throw conflict("TIME_RECOVERY_TARGET_REQUIRED");
    var gate = runs.gate(run);
    if (gate != null && Gate.RECOVERING.equals(gate.mode())) return replaceCandidate(run, request, target, gate);
    boolean resume = run.phase() == Phase.STOPPED;
    if (resume && !run.runSpecFingerprint().equals(request.resumeRunSpecFingerprint())) {
      throw conflict("TIME_EXECUTION_RUN_SPEC_MISMATCH");
    }
    if ((!resume && (run.phase() != Phase.PREPARED || request.resumeRunSpecFingerprint() != null)) || gate == null
        || (!Gate.PAUSED.equals(gate.mode()) && (resume || !Gate.RUNNING.equals(gate.mode())))) {
      throw conflict("TIME_RECOVERY_GATE_NOT_AVAILABLE");
    }
    if (request.expectedGateRevision() != gate.revision()) throw conflict("TIME_RECOVERY_GATE_REVISION_MISMATCH");
    var worker = runs.workerBase(run);
    if (worker == null || !worker.commandId().equals(gate.commandId()) || !worker.sessionId().equals(gate.sessionId())
        || (resume ? !closedOrRetired(run, worker) : !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state()))) {
      throw conflict("TIME_RECOVERY_ORIGINAL_WORKER_MISSING");
    }
    if (!resume && worker.sessionId().equals(target.sessionId())) throw conflict("TIME_RECOVERY_REPLACEMENT_REQUIRED");
    if (!worker.sdkDigest().equals(target.sdkDigest())) throw conflict("TIME_RECOVERY_SDK_MISMATCH");
    var assignments = runs.assignments(run);
    if (assignments.isEmpty() || assignments.stream().anyMatch(unit -> !Assignment.ARMED.equals(unit.state())
        || !gate.workerId().equals(unit.workerId()) || !gate.sessionId().equals(unit.sessionId()))) {
      throw conflict("TIME_RECOVERY_ORIGINAL_OWNER_MISSING");
    }
    var command = run.workerCommand(id(), target.workerId(), target.sessionId(), references(run), null);
    var candidate = new WorkerCommand(run.operationId(), command.commandId(), target.workerId(), target.sessionId(),
        target.sdkDigest(), command.digest(), "ISSUED", null, null);
    boolean strict = strict(run);
    if (strict && async==null) throw conflict("STRICT_ASYNC_RUNTIME_DISABLED");
    var basis = new Basis(new Snapshot(gate, assignments), worker, candidate,
        strict ? List.of() : execution.recoveryHeads(run, assignments),
        strict ? async.recoveryDigest(run,false) : execution.recoveryDigest(run, null), resume, null);
    var decision = new Decision(run.operationId(), request.recoveryId(), gate.revision(), WorkerPreparationCodec.write(basis),
        State.FENCED, null);

    // 先关闭旧权，后验材料。缺失帧保留原决定和接管责任，无法开放新执行权。
    if (resume) {
      if (runs.assignTask(run) != 1) throw conflict("TIME_RECOVERY_TASK_ALREADY_ACTIVE");
      changed(runs.phase(run, Phase.PREPARED, null));
    }
    changed(records.insertTimeRecovery(decision));
    changed(runs.fenceSampleGate(gate));
    if (runs.revokeAssignments(run) != assignments.size()) throw conflict("TIME_RECOVERY_AUTHORITY_CHANGED");
    if (!resume) retireWorker(worker, target.sessionId(), Math.incrementExact(gate.revision()));
    changed(runs.audit(id(), run, "TIME_RECOVERY_FENCED"));
    return reply(run, decision);
  }

  private Reply replaceCandidate(Row run, Request request, WorkerPreparation.IdentityProof target, Gate gate) {
    if (request.expectedGateRevision() != gate.revision()) throw conflict("TIME_RECOVERY_GATE_REVISION_MISMATCH");
    var superseded = records.currentTimeRecovery(run.operationId(), gate.revision() - 1);
    if (superseded == null) throw conflict("TIME_RECOVERY_CANDIDATE_MISSING");
    var original = basis(superseded);
    requireFence(run, superseded, original);
    String expectedFingerprint = original.resumeStopped() ? run.runSpecFingerprint() : null;
    if (!Objects.equals(expectedFingerprint, request.resumeRunSpecFingerprint())) {
      throw conflict("TIME_EXECUTION_RUN_SPEC_MISMATCH");
    }
    if (!original.worker().sdkDigest().equals(target.sdkDigest())) throw conflict("TIME_RECOVERY_SDK_MISMATCH");
    if (original.worker().sessionId().equals(target.sessionId()) || candidateSessionUsed(run, original, target.sessionId())) {
      throw conflict("TIME_RECOVERY_REPLACEMENT_REQUIRED");
    }

    // 原执行权继续关闭，新候选沿用原快照和 R。过时回执最多读取被替换的决定。
    var command = run.workerCommand(id(), target.workerId(), target.sessionId(), references(run), null);
    var candidate = new WorkerCommand(run.operationId(), command.commandId(), target.workerId(), target.sessionId(),
        target.sdkDigest(), command.digest(), "ISSUED", null, null);
    var next = new Basis(original.prior(), original.worker(), candidate, original.heads(), original.inputDigest(),
        original.resumeStopped(), superseded.recoveryId());
    var replacement = new Decision(run.operationId(), request.recoveryId(), gate.revision(),
        WorkerPreparationCodec.write(next), State.FENCED, null);
    changed(records.timeRecoveryState(superseded, State.SUPERSEDED, null));
    changed(records.insertTimeRecovery(replacement));
    changed(runs.fenceSampleGate(gate));
    retireWorker(original.candidate(), target.sessionId(), Math.incrementExact(gate.revision()));
    changed(runs.audit(id(), run, "TIME_RECOVERY_CANDIDATE_REPLACED"));
    return reply(run, replacement);
  }

  boolean closedOrRetired(Row run, WorkerCommand command) {
    return WorkerPreparation.Receipt.CLOSED.equals(command.state()) || workerRetired(run, command);
  }

  boolean workerRetired(Row run, WorkerCommand command) {
    var retirement = records.timeWorkerRetirement(run.operationId(), command.commandId());
    return retirement != null && command.sessionId().equals(retirement.sessionId());
  }

  void retireWorker(WorkerCommand worker, String successorSession, long revision) {
    if (records.timeWorkerRetirement(worker.operationId(), worker.commandId()) == null
        && !WorkerPreparation.Receipt.CLOSED.equals(worker.state())) {
      changed(records.insertTimeWorkerRetirement(new Retirement(worker.operationId(), worker.commandId(),
          worker.sessionId(), successorSession, revision)));
    }
  }

  private boolean candidateSessionUsed(Row run, Basis candidate, String targetSession) {
    while (true) {
      if (candidate.candidate().sessionId().equals(targetSession)) return true;
      if (candidate.previousRecoveryId() == null) return false;
      candidate = basis(requireDecision(run, candidate.previousRecoveryId()));
    }
  }

  Reply read(Row run, String recoveryId) {
    requireTime(run);
    return reply(run, requireDecision(run, recoveryId));
  }

  Preparation prepare(Row run, String recoveryId) {
    var decision = requireDecision(run, recoveryId);
    var basis = basis(decision);
    if (decision.state() == State.ACTIVE || decision.state() == State.SUPERSEDED) {
      return new Preparation(decision, basis.candidate(), List.of());
    }
    requireFence(run, decision, basis);
    List<Rehearsal> proof;
    try {
      proof = evidence(run, basis);
    } catch (RunStartException | IllegalArgumentException failure) {
      return new Preparation(block(run, decision, reason(failure)), basis.candidate(), List.of());
    }
    if (decision.state() == State.BLOCKED) {
      changed(records.timeRecoveryState(decision, State.FENCED, null));
      decision = requireDecision(run, recoveryId);
    }
    return new Preparation(decision, basis.candidate(), proof);
  }

  Reply activate(Row run, String recoveryId, WorkerPreparation.Receipt receipt, InitialUnitPreparation.Ready ready,
      List<ExecutionFrame> rehearsed) {
    var decision = requireDecision(run, recoveryId);
    if (decision.state() == State.ACTIVE || decision.state() == State.SUPERSEDED) return reply(run, decision);
    var basis = basis(decision);
    var gate = requireFence(run, decision, basis);
    var candidate = basis.candidate();
    var wire = candidate.wire(run, references(run));
    var layout = InitialUnitPreparation.Layout.from(wire);
    receipt.require(wire);
    ready.require(wire, layout);
    if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state())) throw conflict("TIME_RECOVERY_WORKER_NOT_READY");
    List<ExecutionFrame> expected;
    try {
      expected = evidence(run, basis).stream().map(Rehearsal::expected).toList();
    } catch (RunStartException | IllegalArgumentException failure) {
      return reply(run, block(run, decision, reason(failure)));
    }
    if (!expected.equals(rehearsed)) return reply(run, block(run, decision, "TIME_RECOVERY_REPLAY_MISMATCH"));

    var placement = new HashMap<String, String>();
    layout.units().forEach(unit -> placement.put(unit.stageId(), unit.replicaId()));
    var heads = new HashMap<String, io.gewu.platform.control.domain.TimeExecution.Head>();
    basis.heads().forEach(head -> heads.put(head.unitId(), head));
    for (var old : runs.assignments(run)) {
      var replica = placement.get(old.stageId());
      if (replica == null) throw conflict("TIME_RECOVERY_LAYOUT_CHANGED");
      var replacement = new Assignment(run.operationId(), old.stageId(), old.unitId(), replica, candidate.workerId(),
          candidate.sessionId(), id(), Math.incrementExact(old.ownerEpoch()), Math.incrementExact(old.assignmentRevision()),
          id(), Assignment.ARMED);
      if (!strict(run)) execution.rebind(run, heads.get(old.unitId()), replacement, recoveryId);
      changed(runs.rearmAssignment(old, replacement));
    }

    // R 尚未覆盖的原帧已在候选 Worker 核对，但仍由新授权显式确认，结果不会在恢复事务内提前派发。
    changed(runs.replaceTimeWorker(basis.worker(), candidate));
    changed(runs.activateRecoveredGate(gate, candidate, layout.digest(),
        basis.resumeStopped() ? Gate.RUNNING : basis.prior().gate().mode()));
    changed(records.timeRecoveryState(decision, State.ACTIVE, null));
    changed(runs.audit(id(), run, "TIME_RECOVERY_ACTIVATED"));
    return reply(run, requireDecision(run, recoveryId));
  }

  private List<Rehearsal> evidence(Row run, Basis basis) {
    if (strict(run)) {
      if (async==null || !basis.inputDigest().equals(async.recoveryDigest(run,true))) throw conflict("STRICT_ASYNC_RECOVERY_MATERIAL_CHANGED");
      return List.of();
    }
    if (!basis.heads().equals(execution.recoveryHeads(run, basis.prior().assignments()))) {
      throw conflict("TIME_RECOVERY_MATERIAL_CHANGED");
    }
    var material = execution.recoveryMaterial(run, basis.heads());
    if (!basis.inputDigest().equals(execution.recoveryDigest(run, material.processed()))) {
      throw conflict("TIME_RECOVERY_MATERIAL_CHANGED");
    }
    return material.rehearsals();
  }

  private Gate requireFence(Row run, Decision decision, Basis basis) {
    var gate = runs.gate(run);
    var original = basis.prior().gate();
    var revoked = basis.prior().assignments().stream().map(unit -> new Assignment(unit.operationId(), unit.stageId(),
        unit.unitId(), unit.replicaId(), unit.workerId(), unit.sessionId(), unit.permitId(), unit.ownerEpoch(),
        Math.incrementExact(unit.assignmentRevision()), unit.commitBranchId(), Assignment.REVOKED)).toList();
    if (run.phase() != Phase.PREPARED || gate == null || !Gate.RECOVERING.equals(gate.mode())
        || gate.revision() != decision.expectedGateRevision() + 1
        || !new Gate(original.operationId(), original.runId(), original.runScope(), original.decisionId(), original.commandId(),
            original.workerId(), original.sessionId(), original.layoutDigest(), gate.mode(), gate.revision()).equals(gate)
        || !Objects.equals(basis.worker(), runs.workerBase(run)) || !revoked.equals(runs.assignments(run))) {
      throw conflict("TIME_RECOVERY_FENCE_CHANGED");
    }
    return gate;
  }

  private Reply reply(Row run, Decision decision) {
    var candidate = basis(decision).candidate();
    var gate = runs.gate(run);
    var pending = !strict(run) && decision.state() == State.ACTIVE && run.phase() == Phase.PREPARED
        && candidate.commandId().equals(gate.commandId()) && candidate.sessionId().equals(gate.sessionId())
        ? execution.pendingCaptures(run, new Snapshot(gate, runs.assignments(run)))
        : List.<io.gewu.platform.control.domain.TimeExecution.Confirmation>of();
    return new Reply(decision.recoveryId(), run.runId(), run.runScope(), decision.state(), decision.failure(),
        candidate.workerId(), candidate.sessionId(), gate.revision(), pending);
  }

  private Decision block(Row run, Decision decision, String failure) {
    if (decision.state() == State.BLOCKED && Objects.equals(decision.failure(), failure)) return decision;
    changed(records.timeRecoveryState(decision, State.BLOCKED, failure));
    changed(runs.audit(id(), run, "TIME_RECOVERY_BLOCKED"));
    return requireDecision(run, decision.recoveryId());
  }

  private Decision requireDecision(Row run, String id) {
    var decision = records.timeRecovery(run.operationId(), id);
    if (decision == null) throw new RunStartException("TIME_RECOVERY_NOT_FOUND", 404);
    return decision;
  }

  private List<Reference> references(Row run) {
    var refs = runs.references(run);
    if (refs.isEmpty() || refs.stream().anyMatch(ref -> ref.state() != ReferenceState.ACQUIRED)) {
      throw conflict("RUN_REFERENCES_PENDING");
    }
    return refs;
  }

  static void requireTime(Row run) {
    if (run.planPayload() == null || (!strict(run) && !InputProgress.usesPointTime(ExecutionPlanCodec.read(run.spec().frozen())))) {
      throw conflict("TIME_EXECUTION_PLAN_REQUIRED");
    }
  }

  private static boolean strict(Row run) {
    return io.gewu.platform.plan.StrictAsyncPlan.uses(ExecutionPlanCodec.read(run.spec().frozen()));
  }

  private static Basis basis(Decision decision) {
    return WorkerPreparationCodec.read(decision.basisPayload().getBytes(StandardCharsets.UTF_8), Basis.class);
  }

  private static String reason(Exception failure) {
    return failure instanceof RunStartException known ? known.code() : "TIME_RECOVERY_MATERIAL_INVALID";
  }

  private static String id() { return UUID.randomUUID().toString(); }

  private static void changed(int count) {
    if (count != 1) throw conflict("TIME_RECOVERY_CONDITIONAL_WRITE_FAILED");
  }

  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
}
