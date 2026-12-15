package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleCheckpoint.PackageProof;
import io.gewu.platform.control.domain.SampleCheckpoint.Phase;
import io.gewu.platform.control.domain.SampleCheckpoint.Progress;
import io.gewu.platform.control.domain.SampleCheckpoint.Record;
import io.gewu.platform.control.domain.SampleCheckpoint.Reference;
import io.gewu.platform.control.domain.SampleCheckpoint.State;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleTermination.Decision;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.Map;
import java.util.UUID;

/** 运行行锁下分配检查点与用途身份。远端回执由协调器在锁外查询或提交。 */
final class MyBatisSampleCheckpoint {
  private final RunStartMapper mapper;
  private final MyBatisSampleIngress ingress;
  private final MyBatisSampleExecution execution;

  MyBatisSampleCheckpoint(RunStartMapper mapper,MyBatisSampleIngress ingress,MyBatisSampleExecution execution) {
    this.mapper=mapper;
    this.ingress=ingress;
    this.execution=execution;
  }

  void freeze(Row run,Decision stop,Snapshot authority) {
    var worker=mapper.worker(run);
    if (worker==null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(worker.state())
        || !worker.commandId().equals(authority.gate().commandId()) || !worker.sessionId().equals(authority.gate().sessionId()))
      throw conflict("SAMPLE_CHECKPOINT_WORKER_PROOF_MISSING");
    var refs=mapper.references(run);
    if (refs.isEmpty() || refs.stream().anyMatch(ref -> ref.state()!=ReferenceState.ACQUIRED))
      throw conflict("SAMPLE_CHECKPOINT_RUNTIME_REFERENCE_MISSING");
    var manifest=mapper.sampleSource(run);
    if (manifest==null) throw conflict("SAMPLE_CHECKPOINT_INPUT_MISSING");
    new SampleInput.Manifest(manifest,mapper.sampleRecords(run)).receipt();
    var material=execution.recoverable(run,authority);
    if (material.protectedPosition()!=stop.cutoff() || material.acceptedPosition()!=stop.cutoff() || material.tailFrames()!=0
        || !material.heads().equals(mapper.sampleStateHeads(run))) throw conflict("SAMPLE_CHECKPOINT_FRONTIER_MISMATCH");

    // 原帧和载荷仍在同一持久范围。快照固定来源、归属、每键状态头和前缀，供后续按原计划校验。
    var payload=WorkerPreparationCodec.write(Map.of("manifest",manifest,"ingress",ingress.ready(run),"authority",authority,
        "stateHeads",material.heads(),"confirmedPrefix",material.prefix(),"genesisPrefix",material.genesis(),"sdkDigest",worker.sdkDigest()));
    var checkpoint=new Record(run.operationId(),stop.terminationId(),manifest.manifestDigest(),manifest.recordCount(),
        stop.cutoff(),material.prefix(),material.genesis(),worker.sdkDigest(),SampleRound.hash(payload),payload,Phase.PREPARING);
    changed(mapper.insertSampleCheckpoint(checkpoint));
    for (var ref : refs) {
      changed(mapper.insertCheckpointReference(new Reference(run.operationId(),id(),ref.referenceId(),ref.digest(),
          ref.operatorType(),ref.catalogGeneration(),ref.validationAttemptId(),null,State.PENDING)));
    }
    audit(run,"SAMPLE_CHECKPOINT_FROZEN");
  }

  Progress read(Row run) { return progress(run,require(run)); }

  void requireReady(Row run) {
    var progress=read(run);
    if (progress.phase()!=Phase.READY || progress.references().stream().anyMatch(ref -> ref.state()!=State.ACQUIRED))
      throw conflict("SAMPLE_CHECKPOINT_REFERENCES_PENDING");
  }

  Progress record(Row run,String referenceId,PackageProof proof) {
    new Identity(proof.sourceOperationId());
    var checkpoint=require(run);
    var current=mapper.checkpointReferences(run).stream().filter(ref -> ref.referenceId().equals(referenceId)).findFirst()
        .orElseThrow(() -> conflict("SAMPLE_CHECKPOINT_REFERENCE_UNKNOWN"));
    switch (proof.state()) {
      case "ACTIVE" -> {
        if (current.state()==State.ACQUIRED && proof.sourceOperationId().equals(current.sourceOperationId()))
          return progress(run,checkpoint);
        if (checkpoint.phase()!=Phase.PREPARING || current.state()!=State.PENDING)
          throw conflict("SAMPLE_CHECKPOINT_REFERENCE_STATE_CHANGED");
        changed(mapper.changeCheckpointReference(current,proof.sourceOperationId(),State.ACQUIRED));
        if (mapper.checkpointReferences(run).stream().allMatch(ref -> ref.state()==State.ACQUIRED)) {
          changed(mapper.changeSampleCheckpointPhase(checkpoint,Phase.READY));
          audit(run,"SAMPLE_CHECKPOINT_PROTECTED");
        }
      }
      case "RELEASED" -> {
        if (!proof.sourceOperationId().equals(current.sourceOperationId()))
          throw conflict("SAMPLE_CHECKPOINT_REFERENCE_STATE_CHANGED");
        if (current.state()==State.RELEASED) return progress(run,checkpoint);
        if (checkpoint.phase()!=Phase.DISCARDING || current.state()!=State.ACQUIRED)
          throw conflict("SAMPLE_CHECKPOINT_REFERENCE_STATE_CHANGED");
        changed(mapper.changeCheckpointReference(current,proof.sourceOperationId(),State.RELEASED));
        if (mapper.checkpointReferences(run).stream().allMatch(ref -> ref.state()==State.RELEASED)) {
          changed(mapper.changeSampleCheckpointPhase(checkpoint,Phase.DISCARDED));
          audit(run,"SAMPLE_CHECKPOINT_DISCARDED");
        }
      }
      default -> throw conflict("SAMPLE_CHECKPOINT_REFERENCE_PROOF_INVALID");
    }
    return read(run);
  }

  Progress beginDiscard(Row run) {
    var checkpoint=require(run);
    if (run.phase()!=io.gewu.platform.control.domain.RunStart.Phase.STOPPED)
      throw conflict("SAMPLE_CHECKPOINT_RUN_NOT_STOPPED");
    if (checkpoint.phase()==Phase.DISCARDED || checkpoint.phase()==Phase.DISCARDING) return progress(run,checkpoint);
    if (checkpoint.phase()!=Phase.READY) throw conflict("SAMPLE_CHECKPOINT_REFERENCES_PENDING");
    var resume=mapper.activeSampleResume(run);
    if (resume!=null && resume.state()==io.gewu.platform.control.domain.SampleResume.State.CLAIMED)
      throw conflict("SAMPLE_CHECKPOINT_RESUME_IN_PROGRESS");
    changed(mapper.changeSampleCheckpointPhase(checkpoint,Phase.DISCARDING));
    audit(run,"SAMPLE_CHECKPOINT_DISCARD_REQUESTED");
    return read(run);
  }

  Record require(Row run) {
    var row=mapper.sampleCheckpoint(run);
    if (row==null) throw new RunStartException("SAMPLE_CHECKPOINT_NOT_FOUND",404);
    if (!row.materialDigest().equals(SampleRound.hash(row.materialPayload())))
      throw conflict("SAMPLE_CHECKPOINT_MATERIAL_CHANGED");
    return row;
  }

  private Progress progress(Row run,Record row) {
    var refs=mapper.checkpointReferences(run);
    if (refs.isEmpty()) throw conflict("SAMPLE_CHECKPOINT_REFERENCE_UNKNOWN");
    return new Progress(row.checkpointId(),run.runId(),run.runScope(),run.runSpecFingerprint(),row.manifestDigest(),
        row.manifestRecords(),row.acceptedPosition(),row.confirmedPrefix(),row.sdkDigest(),row.materialDigest(),row.phase(),refs);
  }

  private void audit(Row run,String event) { changed(mapper.audit(id(),run,event)); }
  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
  private static void changed(int rows) {
    if (rows!=1) throw conflict("SAMPLE_CHECKPOINT_WRITE_FAILED");
  }
}
