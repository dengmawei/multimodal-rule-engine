package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.json.AppendEventJsonCodec;
import java.math.BigDecimal;
import java.util.List;

/** 有界来源终止证据。自然结束含有序 INPUT_END，停止仅冻结已接管责任。 */
public final class SampleTermination {
  private SampleTermination() {}

  public static final int MAX_REPORT_EFFECTS=256;
  public static final int MAX_REPORT_BYTES=512*1024;

  public enum Reason { END, STOP }

  public record Decision(String operationId,String terminationId,Reason reason,int cutoff,
      String laneId,Long edgeSequence,Long inboxEpoch,Long unitSequence) {}

  public record Progress(Decision decision,Phase phase,String gateMode,int capturedPositions,boolean workerClosed,
      int pendingPackageReferences,boolean deliveryPending,int pendingDeliveries) {}

  public record Report(String runId,String runScope,String runSpecFingerprint,String manifestDigest,int manifestRecords,
      int acceptedPositions,int capturedPositions,int totalEffects,boolean truncated,String evidence,Progress termination,
      List<SampleExecution.Effect> effects) {
    public Report { effects=List.copyOf(effects); }
  }

  public record Check(int sourcePosition,int outputPosition,String field,String expected,String actual,String verdict) {}

  public static int cutoff(Reason reason,int manifestRecords,int accepted) {
    if (accepted<0 || accepted>manifestRecords) throw new IllegalStateException("SAMPLE_TERMINATION_CURSOR_INVALID");
    if (reason==Reason.END && accepted!=manifestRecords)
      throw new RunStartException("SAMPLE_END_BEFORE_INPUT_ACCEPTED",409);
    return accepted;
  }

  public static boolean completeEvidence(int manifestRecords,int captured,int totalEffects,int returnedEffects,
      boolean naturallyCompleted) {
    return naturallyCompleted && manifestRecords==captured && totalEffects==returnedEffects;
  }

  public static Check compare(Report report,int sourcePosition,int outputPosition,String field,String expected) {
    if (!"COMPLETE".equals(report.evidence()))
      return new Check(sourcePosition,outputPosition,field,expected,null,"INCONCLUSIVE");
    var effect=report.effects().stream().filter(effectRow -> effectRow.sourcePosition()==sourcePosition
        && effectRow.outputPosition()==outputPosition).findFirst().orElse(null);
    var actual=effect==null ? null : new AppendEventJsonCodec().decode(effect.eventPayload()).payload().values().get(field);
    String value=exactNumber(actual);
    boolean matches=value!=null && new BigDecimal(expected).compareTo(new BigDecimal(value))==0;
    return new Check(sourcePosition,outputPosition,field,expected,value,matches ? "PASS" : "FAIL");
  }

  private static String exactNumber(PublicValue value) {
    if (value instanceof PublicValue.DecimalValue decimal) return decimal.value().toPlainString();
    if (value instanceof PublicValue.Int64Value integer) return Long.toString(integer.value());
    if (value instanceof PublicValue.Int32Value integer) return Integer.toString(integer.value());
    return null;
  }
}
