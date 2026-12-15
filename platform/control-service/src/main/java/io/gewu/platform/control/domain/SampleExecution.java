package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 控制面权威帧及同库隔离捕获。ISSUED 只保管原轮次，帧提交与可恢复确认分别持久化。 */
public final class SampleExecution {
  private SampleExecution() {}
  public static final String ISSUED="ISSUED";
  public static final String COMMITTED="COMMITTED";
  public static final String CONFIRMED="RECOVERY_CONFIRMED";
  public static final String CAPTURED="CAPTURED";
  public static final long DEFAULT_COMMIT_PERMIT_MILLIS=60_000;
  public static final int MAX_CAPTURE_EFFECTS=SampleInput.MAX_RECORDS*SampleRound.MAX_OUTPUTS;

  public record Binding(String operationId,String gateDecisionId,String stageId,String unitId,
      String sinkUnitId,String sinkProfile,String sinkDigest,String outputExchangeId) {}

  public record StateHead(String operationId,String unitId,String keyDigest,int sourcePosition,long unitSequence) {}
  public record ConfirmedFrontier(String operationId,int sourcePosition,String prefixDigest) {}

  /** 绑定本次调用的提交期限。轮次及其业务输入仍以原 Work 为准。 */
  public record CommitPermit(String workDigest,long deadlineMillis) {
    public CommitPermit {
      new PackageDigest(workDigest);
      if (deadlineMillis<=0) throw new IllegalArgumentException("SAMPLE_COMMIT_PERMIT_DEADLINE_REQUIRED");
    }

    public void require(SampleRound.Work work,long nowMillis) {
      if (!workDigest.equals(work.digest())) throw new RunStartException("SAMPLE_COMMIT_PERMIT_MISMATCH",409);
      if (nowMillis>=deadlineMillis) throw new RunStartException("SAMPLE_COMMIT_PERMIT_EXPIRED",409);
    }
  }

  /** 有候选结果待提交时才签发本次许可，已结算帧按原结果返回。 */
  public record IssuedFrame(Frame frame,CommitPermit permit) {}

  public record Frame(String operationId,int sourcePosition,String workDigest,String workPayload,String previousPrefix,
      String prefixDigest,String resultPayload,String state) {
    public SampleRound.Work work() {
      var work=WorkerPreparationCodec.read(workPayload.getBytes(StandardCharsets.UTF_8),SampleRound.Work.class);
      if (!workDigest.equals(work.digest()) || sourcePosition!=work.sequence())
        throw new IllegalStateException("SAMPLE_FRAME_WORK_CORRUPT");
      return work;
    }

    public SampleRound.Result result() {
      if (resultPayload==null) throw new RunStartException("SAMPLE_FRAME_NOT_COMMITTED",409);
      var result=WorkerPreparationCodec.read(resultPayload.getBytes(StandardCharsets.UTF_8),SampleRound.Result.class);
      var work=work();
      result.require(work);
      if (!SampleRound.framePrefix(previousPrefix,work,result).equals(prefixDigest))
        throw new IllegalStateException("SAMPLE_FRAME_PREFIX_CORRUPT");
      return result;
    }

    public Progress progress() {
      int outputs=resultPayload==null ? 0 : result().events().size();
      return new Progress(sourcePosition,workDigest,prefixDigest,outputs,state);
    }
  }

  public record Progress(int sourcePosition,String workDigest,String prefixDigest,int outputCount,String state) {}
  public record Effect(String operationId,int sourcePosition,int outputPosition,String eventId,String effectId,
      String eventDigest,String eventPayload) {}
  public record Captured(Progress frame,List<Effect> effects) {
    public Captured { effects=List.copyOf(effects); }
  }
}
