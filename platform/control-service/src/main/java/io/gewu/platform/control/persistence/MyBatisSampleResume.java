package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Reference;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleResume.*;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 原范围的声明与历史前缀核验。调用者持有相关运行行锁，远端运维操作在事务之外。 */
final class MyBatisSampleResume {
  private final RunStartMapper mapper;
  private final MyBatisSampleCheckpoint checkpoint;
  private final MyBatisSampleIngress ingress;
  private final MyBatisSampleExecution execution;

  MyBatisSampleResume(RunStartMapper mapper,MyBatisSampleCheckpoint checkpoint,MyBatisSampleIngress ingress,
      MyBatisSampleExecution execution) {
    this.mapper=mapper;
    this.checkpoint=checkpoint;
    this.ingress=ingress;
    this.execution=execution;
  }

  Row replay(Row old,Row next,Request request) {
    var claim=mapper.sampleResume(next);
    if (claim==null || !old.operationId().equals(claim.sourceOperationId())
        || !request.checkpointId().equals(claim.checkpointId()) || !request.runSpecFingerprint().equals(next.runSpecFingerprint()))
      throw conflict("SAMPLE_RESUME_REQUEST_CONFLICT");
    return next;
  }

  SampleCheckpoint.Record requireSource(Row old,Request request) {
    if (old.phase()!=Phase.STOPPED) throw conflict("SAMPLE_RESUME_SOURCE_NOT_STOPPED");
    if (!request.runSpecFingerprint().equals(old.runSpecFingerprint())) throw conflict("SAMPLE_RESUME_RUN_SPEC_MISMATCH");
    var proof=checkpoint.require(old);
    if (!request.checkpointId().equals(proof.checkpointId())) throw conflict("SAMPLE_RESUME_CHECKPOINT_MISMATCH");
    checkpoint.requireReady(old);
    if (mapper.activeSampleResume(old)!=null) throw conflict("SAMPLE_RESUME_CHECKPOINT_ALREADY_USED");
    return proof;
  }

  PackageOrigin packageOrigin(Row run,Reference reference) {
    var claim=mapper.sampleResume(run);
    if (claim==null) return null;
    var original=source(run,claim);
    var match=mapper.checkpointReferences(original).stream()
        .filter(ref -> ref.state()==SampleCheckpoint.State.ACQUIRED && ref.digest().equals(reference.digest())
            && ref.operatorType().equals(reference.operatorType()) && ref.catalogGeneration().equals(reference.catalogGeneration())
            && ref.validationAttemptId().equals(reference.validationAttemptId()))
        .findFirst().orElseThrow(() -> conflict("SAMPLE_RESUME_PACKAGE_PROOF_MISSING"));
    return new PackageOrigin(claim.checkpointId(),match.referenceId(),match.sourceOperationId());
  }

  WorkerPreparation.RecoveryPoint recoveryPoint(Row run,String sdk) {
    var claim=mapper.sampleResume(run);
    if (claim==null) return null;
    if (!claim.sdkDigest().equals(sdk)) throw conflict("SAMPLE_RESUME_SDK_MISMATCH");
    return new WorkerPreparation.RecoveryPoint(claim.confirmedPosition(),claim.confirmedPrefix());
  }

  boolean restore(Row run,Gate gate,InitialUnitPreparation.Layout layout) {
    var claim=mapper.sampleResume(run);
    if (claim==null) return false;
    if (claim.state()!=State.CLAIMED) throw conflict("SAMPLE_RESUME_CLAIM_CHANGED");
    var old=source(run,claim);
    var proof=checkpoint.require(old);
    if (proof.phase()!=SampleCheckpoint.Phase.READY || !claim.checkpointId().equals(proof.checkpointId())
        || !claim.materialDigest().equals(proof.materialDigest())) throw conflict("SAMPLE_RESUME_CHECKPOINT_MISMATCH");
    var expected=WorkerPreparationCodec.read(proof.materialPayload().getBytes(StandardCharsets.UTF_8),Material.class);
    var oldGate=mapper.gate(old);
    if (oldGate==null || !Gate.CLOSED.equals(oldGate.mode())
        || !expected.authority().gate().decisionId().equals(oldGate.decisionId())
        || !expected.authority().gate().layoutDigest().equals(oldGate.layoutDigest())
        || !expected.ingress().equals(ingress.ready(old)) || !expected.manifest().equals(mapper.sampleSource(old))
        || !expected.stateHeads().equals(mapper.sampleStateHeads(old))
        || !claim.confirmedPrefix().equals(expected.confirmedPrefix()) || !claim.genesisPrefix().equals(expected.genesisPrefix())
        || !claim.sdkDigest().equals(expected.sdkDigest())) throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
    execution.verifyStoppedPrefix(old,claim);
    restoreAssignments(run,gate,layout,old,expected.authority().assignments());
    restoreSample(run,gate,old,expected,claim);
    changed(mapper.audit(id(),run,"SAMPLE_RESUME_MATERIAL_RESTORED"));
    return true;
  }

  private void restoreAssignments(Row run,Gate gate,InitialUnitPreparation.Layout layout,Row old,List<Assignment> frozen) {
    var templates=layout.units().stream().collect(Collectors.toMap(InitialUnitPreparation.Unit::stageId,Function.identity()));
    var oldOwners=mapper.assignments(old);
    if (frozen.isEmpty() || oldOwners.size()!=frozen.size()
        || !templates.keySet().equals(frozen.stream().map(Assignment::stageId).collect(Collectors.toSet())))
      throw conflict("SAMPLE_RESUME_UNIT_MISMATCH");
    var byUnit=oldOwners.stream().collect(Collectors.toMap(Assignment::unitId,Function.identity()));
    for (var original : frozen) {
      var revoked=byUnit.get(original.unitId());
      var before=new Assignment(original.operationId(),original.stageId(),original.unitId(),original.replicaId(),
          original.workerId(),original.sessionId(),original.permitId(),original.ownerEpoch(),Math.incrementExact(original.assignmentRevision()),
          original.commitBranchId(),Assignment.REVOKED);
      if (!before.equals(revoked) || !Assignment.ARMED.equals(original.state()))
        throw conflict("SAMPLE_RESUME_UNIT_MISMATCH");
      var placement=templates.get(original.stageId());
      // STOP 已把归属修订推进一次；新许可继续递增，保留撤权在两次授予之间的顺序。
      changed(mapper.insertAssignment(new Assignment(run.operationId(),original.stageId(),original.unitId(),
          placement.replicaId(),gate.workerId(),gate.sessionId(),id(),Math.incrementExact(original.ownerEpoch()),
          Math.incrementExact(revoked.assignmentRevision()),id(),Assignment.ARMED)));
    }
  }

  private void restoreSample(Row run,Gate gate,Row old,Material expected,Claim claim) {
    var material=expected.manifest();
    var source=new SampleInput.Source(run.operationId(),run.runId(),run.runScope(),run.runSpecFingerprint(),material.unitId(),
        material.connectorProfile(),material.connectorDigest(),material.manifestId(),material.sourceNodeId(),material.sourcePortId(),
        material.recordCount(),material.manifestDigest());
    var records=mapper.sampleRecords(old);
    new SampleInput.Manifest(source,records).receipt();
    changed(mapper.insertSampleSource(source));
    if (mapper.insertSampleRecords(source,records)!=records.size()) throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
    var input=expected.ingress();
    changed(mapper.insertIngressSource(new SampleIngress.Source(run.operationId(),run.runScope(),gate.decisionId(),gate.layoutDigest(),
        source.manifestDigest(),Math.incrementExact(input.source().sourceEpoch()),claim.confirmedPosition())));
    for (var lane : input.lanes()) {
      changed(mapper.insertIngressLane(new SampleIngress.Lane(run.operationId(),lane.laneId(),lane.sourceUnitId(),lane.edgeId(),
          lane.exchangeId(),lane.targetUnitId(),lane.inputPortId(),lane.acceptedSequence())));
    }
    for (var box : input.inboxes()) {
      changed(mapper.insertUnitInbox(new SampleIngress.Inbox(run.operationId(),box.unitId(),box.inboxEpoch(),box.acceptedSequence())));
    }
    for (var route : mapper.sampleKeyRoutes(old)) {
      changed(mapper.insertSampleKeyRoute(new SampleIngress.KeyRoute(run.operationId(),route.keyDomain(),route.keyDigest(),
          route.laneId(),route.unitId())));
    }
    // 同库有限样本保存前缀的本次运行投影。原载荷、投递/效果身份和前缀字节保持不变，不重新执行或派发。
    if (mapper.inheritSampleFrames(run,claim)!=claim.confirmedPosition()) throw conflict("SAMPLE_RESUME_MATERIAL_CHANGED");
    for (int position=1;position<=claim.confirmedPosition();position++) {
      for (var delivery : ingress.receipt(old,position).deliveries()) {
        changed(mapper.insertInboxDelivery(new SampleIngress.Delivery(run.operationId(),position,delivery.eventId(),
            delivery.eventDigest(),delivery.laneId(),delivery.targetUnitId(),delivery.edgeSequence(),delivery.inboxEpoch(),
            delivery.unitSequence(),delivery.deliveryId())));
      }
      for (var effect : execution.captured(old,position).effects()) {
        changed(mapper.insertCaptureEffect(new SampleExecution.Effect(run.operationId(),position,effect.outputPosition(),
            effect.eventId(),effect.effectId(),effect.eventDigest(),effect.eventPayload())));
      }
    }
    for (var head : expected.stateHeads()) {
      changed(mapper.insertSampleStateHead(new SampleExecution.StateHead(run.operationId(),head.unitId(),head.keyDigest(),
          head.sourcePosition(),head.unitSequence())));
    }
    if (claim.confirmedPosition()>0) changed(mapper.insertConfirmedFrontier(new SampleExecution.ConfirmedFrontier(
        run.operationId(),claim.confirmedPosition(),claim.confirmedPrefix())));
    execution.verifyStoppedPrefix(run,claim);
  }

  void consume(Row run) {
    var claim=mapper.sampleResume(run);
    if (claim==null) return;
    if (claim.state()!=State.CLAIMED) throw conflict("SAMPLE_RESUME_CLAIM_CHANGED");
    execution.verifyStoppedPrefix(run,claim);
    changed(mapper.changeSampleResume(claim,State.CONSUMED));
    changed(mapper.audit(id(),run,"SAMPLE_RESUME_ACTIVATED"));
  }

  void releaseUnconsumed(Row run) {
    var claim=mapper.sampleResume(run);
    if (claim!=null && claim.state()==State.CLAIMED) {
      changed(mapper.changeSampleResume(claim,State.RELEASED));
      changed(mapper.audit(id(),run,"SAMPLE_RESUME_CLAIM_RELEASED"));
    }
  }

  private Row source(Row run,Claim claim) {
    var old=mapper.originalRun(run,claim.sourceOperationId());
    if (old==null || old.phase()!=Phase.STOPPED || !old.runSpecFingerprint().equals(run.runSpecFingerprint()))
      throw conflict("SAMPLE_RESUME_SOURCE_NOT_STOPPED");
    return old;
  }

  private record Material(SampleInput.Source manifest,SampleIngress.Ready ingress,Snapshot authority,
      List<SampleExecution.StateHead> stateHeads,String confirmedPrefix,String genesisPrefix,String sdkDigest) {}

  private static void changed(int count) {
    if (count!=1) throw conflict("SAMPLE_RESUME_CONDITIONAL_WRITE_FAILED");
  }

  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
}
