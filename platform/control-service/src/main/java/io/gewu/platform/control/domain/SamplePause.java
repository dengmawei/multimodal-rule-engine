package io.gewu.platform.control.domain;

/** 暂停只收紧运行门，同一会话保留原 Unit 执行授权。 */
public final class SamplePause {
  private SamplePause() {}

  public enum Phase { PAUSING, PAUSED, RESUMED, SUPERSEDED }

  public record Decision(String operationId,String pauseId,long expectedGateRevision,int acceptedPosition,int issuedPosition,
      int confirmedPosition,String confirmedPrefix,Phase phase) {
    public void requireIssued(int position) {
      if (position<1 || position>issuedPosition) throw new RunStartException("SAMPLE_PAUSE_CUTOFF",409);
    }

    public Progress progress(int position,String prefix) {
      return new Progress(pauseId,expectedGateRevision,acceptedPosition,issuedPosition,position,prefix,phase);
    }

    public Progress progress() { return progress(confirmedPosition,confirmedPrefix); }
  }

  public record Progress(String pauseId,long expectedGateRevision,int acceptedPosition,int issuedPosition,
      int confirmedPosition,String confirmedPrefix,Phase phase) {}
}
