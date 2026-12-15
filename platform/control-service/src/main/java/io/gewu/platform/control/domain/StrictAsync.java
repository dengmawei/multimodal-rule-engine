package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.StrictAsyncWork.*;
import java.util.List;

/** 外部读取仅投影进度。开始/尝试/终结的工作材料只在控制面和准备好的 Worker 间传递。 */
public final class StrictAsync {
  private StrictAsync() {}
  public record Input(String deliveryId, String event) {
    public Input { new Identity(deliveryId); if (event == null) throw new IllegalArgumentException("ASYNC_EVENT_REQUIRED"); }
  }
  public record Marker(String deliveryId,String deviceId,String kind,long position) {
    public Marker {
      new Identity(deliveryId);
      new Identity(deviceId);
      if (!java.util.Set.of("WATERMARK","BARRIER").contains(kind) || position<0)
        throw new IllegalArgumentException("STRICT_ASYNC_MARKER_INVALID");
    }
  }
  public record ControlFrame(Marker marker,String scope,String stage,String unit,long inputSeq,long stateSeq,
      String previousDigest,java.util.Map<String,String> state) {
    public ControlFrame { state=java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(state)); }
    public String digest() { return io.gewu.platform.plan.SampleRound.hash(io.gewu.platform.plan.WorkerPreparationCodec.write(this)); }
  }
  public record View(String runScope, String deliveryId, String unitId, long inputSeq, String phase,
      String requestId, long stateSeq, long confirmedSeq, long settledCursor, String attemptId,
      int attemptNo, String outcome, long deadlineMillis,Marker publishedMarker, Long recordStateSeq,
      List<TimerReceipt> timerFrames) {
    public View { timerFrames=List.copyOf(timerFrames); }
  }
  public record TimerReceipt(String name,long generation,long stateSeq,String frameDigest) {}
  public record Ticket(String operationId,String deliveryId,String runScope,String tenantId,String orgId,String spaceId,
      String serviceActor,String dispatchGroup) {}
  public record Lease(Ticket ticket,String id) {}
  public record Candidate(StartFrame start,Outcome outcome,EndFrame end,TimerFrame timer) {}
  public record PendingPage(List<String> deliveries) {
    public PendingPage { deliveries=List.copyOf(deliveries); }
  }
  public record Step(View view, Start start, Attempt attempt, Complete complete, TimerWork timer, String workerId) {
    public Step(View view,Start start,Attempt attempt,Complete complete) { this(view,start,attempt,complete,null,null); }
    public Step(View view,Start start,Attempt attempt,Complete complete,TimerWork timer) {
      this(view,start,attempt,complete,timer,null);
    }
  }
  public record Results(String runScope, String requestId, String frameDigest, List<String> events) {
    public Results { events=List.copyOf(events); }
  }
  public record Captures(long total, List<io.gewu.platform.plan.DebugRun.Effect> effects) {
    public Captures { effects=List.copyOf(effects); }
  }
  public record Limits(int retainedInputs, long timeoutMillis, long attemptMillis, int maxAttempts) {
    public Limits {
      if (retainedInputs < 1 || retainedInputs > 256 || timeoutMillis < 100 || timeoutMillis > 600_000
          || attemptMillis < 100 || attemptMillis > timeoutMillis || maxAttempts < 1 || maxAttempts > 8)
        throw new IllegalArgumentException("STRICT_ASYNC_LIMIT_INVALID");
    }
  }
}
