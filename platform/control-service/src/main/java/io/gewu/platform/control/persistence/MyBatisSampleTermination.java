package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.ReferenceState;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.SampleExecution.Effect;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.SampleTermination.*;
import io.gewu.platform.plan.WorkerPreparation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;

/** 控制标记和样本证据由启动行锁保护。捕获报告从持久效果重建。 */
final class MyBatisSampleTermination {
  private final RunStartMapper mapper;
  private final MyBatisSampleIngress ingress;
  private final MyBatisSampleExecution execution;
  private final MyBatisSampleDelivery delivery;

  MyBatisSampleTermination(RunStartMapper mapper,MyBatisSampleIngress ingress,MyBatisSampleExecution execution,MyBatisSampleDelivery delivery) {
    this.mapper=mapper; this.ingress=ingress; this.execution=execution; this.delivery=delivery;
  }

  void begin(Row run,Gate gate,Reason reason) {
    var route=ingress.ready(run);
    var manifest=Objects.requireNonNull(mapper.sampleSource(run));
    int cutoff=SampleTermination.cutoff(reason,manifest.recordCount(),route.source().acceptedPosition());
    Decision decision;
    if (reason==Reason.END) {
      if (route.lanes().size()!=1 || route.inboxes().size()!=1)
        throw conflict("SAMPLE_END_ROUTE_UNSUPPORTED");
      var lane=route.lanes().get(0);
      var inbox=route.inboxes().get(0);
      if (lane.acceptedSequence()!=cutoff || inbox.acceptedSequence()!=cutoff)
        throw conflict("SAMPLE_END_DATA_PREFIX_MISMATCH");
      long nextEdge=Math.incrementExact(lane.acceptedSequence());
      long nextUnit=Math.incrementExact(inbox.acceptedSequence());
      decision=new Decision(run.operationId(),id(),reason,cutoff,lane.laneId(),nextEdge,inbox.inboxEpoch(),nextUnit);
      // INPUT_END 占同一 Lane 和入箱的下一个位置，来源 DATA 游标维持在最后一条数据。
      changed(mapper.advanceIngressLane(lane,nextEdge));
      changed(mapper.advanceUnitInbox(inbox,nextUnit));
    } else {
      decision=new Decision(run.operationId(),id(),reason,cutoff,null,null,null,null);
    }
    changed(mapper.insertSampleTermination(decision));
    changed(mapper.drainSampleGate(gate));
  }

  Progress progress(Row run) {
    var decision=mapper.sampleTermination(run);
    if (decision==null) throw new RunStartException("SAMPLE_TERMINATION_NOT_FOUND",404);
    var worker=mapper.worker(run);
    int pending=delivery.summary(run).pendingDeliveries();
    return new Progress(decision,run.phase(),Objects.requireNonNull(mapper.gate(run)).mode(),mapper.capturedSampleCount(run),
        worker!=null && WorkerPreparation.Receipt.CLOSED.equals(worker.state()),
        (int)mapper.references(run).stream().filter(ref -> ref.state()!=ReferenceState.CLOSED).count(),pending>0,pending);
  }

  boolean drained(Row run,Progress progress) {
    var decision=progress.decision();
    if (progress.capturedPositions()<decision.cutoff()) return false;
    var registered=ingress.ready(run);
    if (progress.capturedPositions()!=decision.cutoff() || registered.source().acceptedPosition()!=decision.cutoff())
      throw conflict("SAMPLE_TERMINATION_CUTOFF_MISMATCH");
    if (decision.reason()==Reason.END) {
      var lane=registered.lanes().get(0);
      var inbox=registered.inboxes().get(0);
      if (!lane.laneId().equals(decision.laneId()) || lane.acceptedSequence()!=decision.edgeSequence()
          || inbox.inboxEpoch()!=decision.inboxEpoch() || inbox.acceptedSequence()!=decision.unitSequence()
          || decision.unitSequence()!=decision.cutoff()+1L) throw conflict("SAMPLE_END_MARKER_MISMATCH");
    }
    for (int position=1;position<=decision.cutoff();position++) execution.captured(run,position);
    return true;
  }

  Report report(Row run,int limit) {
    if (limit<1 || limit>SampleTermination.MAX_REPORT_EFFECTS) throw new IllegalArgumentException("SAMPLE_REPORT_LIMIT");
    var manifest=mapper.sampleSource(run);
    if (manifest==null) throw new RunStartException("SAMPLE_INPUT_NOT_FOUND",404);
    var source=mapper.ingressSource(run);
    int accepted=source==null ? 0 : source.acceptedPosition();
    int captured=mapper.capturedSampleCount(run);
    if (captured>accepted || accepted>manifest.recordCount()) throw new IllegalStateException("SAMPLE_REPORT_CURSOR_INVALID");
    var effects=new ArrayList<Effect>();
    int total=0;
    long bytes=0;
    boolean truncated=false;
    for (int position=1;position<=captured;position++) {
      for (var effect : execution.captured(run,position).effects()) {
        total++;
        int size=effect.eventPayload().getBytes(StandardCharsets.UTF_8).length;
        if (truncated || effects.size()>=limit || bytes+size>SampleTermination.MAX_REPORT_BYTES) {
          truncated=true;
          continue;
        }
        bytes+=size;
        effects.add(effect);
      }
    }
    var terminal=mapper.sampleTermination(run)==null ? null : progress(run);
    boolean complete=SampleTermination.completeEvidence(manifest.recordCount(),captured,total,effects.size(),
        terminal!=null && run.phase()==Phase.COMPLETED && terminal.workerClosed() && terminal.pendingPackageReferences()==0
            && !terminal.deliveryPending());
    return new Report(run.runId(),run.runScope(),run.runSpecFingerprint(),manifest.manifestDigest(),manifest.recordCount(),
        accepted,captured,total,truncated,complete ? "COMPLETE" : "INCONCLUSIVE",terminal,effects);
  }

  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
  private static void changed(int rows) {
    if (rows!=1) throw new IllegalStateException("SAMPLE_TERMINATION_WRITE_FAILED");
  }
}
