package io.gewu.platform.control.domain;

import java.util.List;

/** 原运行已确认的停止边界和独立恢复用途。它们的生命周期晚于计算资源关闭。 */
public final class SampleCheckpoint {
  private SampleCheckpoint() {}

  public enum Phase { PREPARING, READY, DISCARDING, DISCARDED }
  public enum State { PENDING, ACQUIRED, RELEASED }

  public record Record(String operationId,String checkpointId,String manifestDigest,int manifestRecords,int acceptedPosition,
      String confirmedPrefix,String genesisPrefix,String sdkDigest,String materialDigest,String materialPayload,Phase phase) {}

  public record Reference(String operationId,String referenceId,String parentReferenceId,String digest,String operatorType,
      String catalogGeneration,String validationAttemptId,String sourceOperationId,State state) {}

  public record PackageProof(String sourceOperationId,String state) {}

  public record Progress(String checkpointId,String runId,String runScope,String runSpecFingerprint,String manifestDigest,
      int manifestRecords,int acceptedPosition,String confirmedPrefix,String sdkDigest,String materialDigest,Phase phase,
      List<Reference> references) {
    public Progress { references=List.copyOf(references); }
  }
}
