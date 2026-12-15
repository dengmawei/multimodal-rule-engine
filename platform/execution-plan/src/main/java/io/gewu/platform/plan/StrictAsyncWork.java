package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 严格异步业务责任。持久帧仅标记原 Unit，物理尝试绑定当期会话、分支和 owner。 */
public final class StrictAsyncWork {
  public static final int VALUE_BYTES = 32_768;
  private StrictAsyncWork() {}

  public record Target(String commandId, String sessionId, String runId, String commandDigest,
      String layoutDigest, String stageId, String unitId, String branchId, long ownerEpoch) {
    public Target {
      ids(commandId, sessionId, runId, stageId, unitId, branchId);
      new PackageDigest(commandDigest);
      new PackageDigest(layoutDigest);
      require(ownerEpoch > 0);
    }
  }

  public record Start(Target target, String deliveryId, long inputSeq, long previousStateSeq,
      String previousFrameDigest, String event, long observedMillis, long deadlineMillis,
      int maxAttempts, Map<String,String> state, List<ExecutionRound.Timer> timers,
      @JsonInclude(JsonInclude.Include.NON_NULL) String debugFixtureDigest) {
    public Start(Target target,String deliveryId,long inputSeq,long previousStateSeq,String previousFrameDigest,
        String event,long observedMillis,long deadlineMillis,int maxAttempts,Map<String,String> state,List<ExecutionRound.Timer> timers) {
      this(target,deliveryId,inputSeq,previousStateSeq,previousFrameDigest,event,observedMillis,deadlineMillis,maxAttempts,state,timers,null);
    }
    public Start(Target target, String deliveryId, long inputSeq, long previousStateSeq, String previousFrameDigest,
        String event, long observedMillis, long deadlineMillis, int maxAttempts, Map<String,String> state) {
      this(target,deliveryId,inputSeq,previousStateSeq,previousFrameDigest,event,observedMillis,deadlineMillis,maxAttempts,state,List.of());
    }
    public Start {
      if (debugFixtureDigest != null) new PackageDigest(debugFixtureDigest);
      Objects.requireNonNull(target);
      ids(deliveryId);
      basis(inputSeq, previousStateSeq, previousFrameDigest, event, observedMillis, deadlineMillis, maxAttempts);
      state = snapshot(state);
      timers = List.copyOf(timers);
      require(timers.size() <= 16 && timers.stream().allMatch(t -> t.generation() < inputSeq)
          && timers.stream().map(ExecutionRound.Timer::timerName).distinct().count() == timers.size());
    }
  }

  public record StartFrame(String scope, String stageId, String unitId, String packageDigest,
      String nodeId, String requestId, String deliveryId, long inputSeq, long stateSeq,
      String previousFrameDigest, String event, long observedMillis, long deadlineMillis,
      int maxAttempts, String operationId, String parameters, String continuation, Map<String,String> state,
      String planPayloadDigest, List<ExecutionFrame.TimerChange> timerChanges,
      @JsonInclude(JsonInclude.Include.NON_NULL) String debugFixtureDigest) {
    public StartFrame(String scope,String stageId,String unitId,String packageDigest,String nodeId,String requestId,
        String deliveryId,long inputSeq,long stateSeq,String previousFrameDigest,String event,long observedMillis,
        long deadlineMillis,int maxAttempts,String operationId,String parameters,String continuation,Map<String,String> state,
        String planPayloadDigest,List<ExecutionFrame.TimerChange> timerChanges) {
      this(scope,stageId,unitId,packageDigest,nodeId,requestId,deliveryId,inputSeq,stateSeq,previousFrameDigest,event,
          observedMillis,deadlineMillis,maxAttempts,operationId,parameters,continuation,state,planPayloadDigest,timerChanges,null);
    }
    public StartFrame {
      if (debugFixtureDigest != null) new PackageDigest(debugFixtureDigest);
      ids(scope, stageId, unitId, nodeId, deliveryId, operationId);
      new PackageDigest(packageDigest);
      new PackageDigest(planPayloadDigest);
      require(stateSeq > 0 && requestId.equals(StrictAsyncWork.requestId(scope,stageId,unitId,nodeId,deliveryId,inputSeq)));
      basis(inputSeq, stateSeq - 1, previousFrameDigest, event, observedMillis, deadlineMillis, maxAttempts);
      bounded(parameters);
      bounded(continuation);
      state = snapshot(state);
      timerChanges = List.copyOf(timerChanges);
      require(timerChanges.size() <= 32 && timerChanges.stream().allMatch(change ->
          change.timer().nodeId().value().equals(nodeId) && (change.action() == ExecutionFrame.TimerAction.REGISTER
              ? change.timer().generation() == inputSeq
              : change.action() == ExecutionFrame.TimerAction.CANCEL && change.timer().generation() < inputSeq)));
      require(timerChanges.stream().map(c -> c.timer().timerName()).distinct().count() == timerChanges.size());
    }
    public String digest() { return hash("async-start-frame-v1",this); }
  }

  /** 只有已持久释放的模拟步骤能提供响应；摘要与 A 帧绑定，恢复后仍不能借用线上资源。 */
  public record DebugRead(String fixtureDigest,String releaseId,String area,long observedMillis) {
    public DebugRead {
      new PackageDigest(fixtureDigest);
      ids(releaseId);
      require(area != null && !area.isBlank() && area.length() <= 256 && observedMillis >= 0);
    }
  }
  public record Attempt(Target target, StartFrame frame, long confirmedStateSeq, String attemptId,
      int attemptNo, long deadlineMillis,@JsonInclude(JsonInclude.Include.NON_NULL) DebugRead debugRead) {
    public Attempt(Target target,StartFrame frame,long confirmedStateSeq,String attemptId,int attemptNo,long deadlineMillis) {
      this(target,frame,confirmedStateSeq,attemptId,attemptNo,deadlineMillis,null);
    }
    public Attempt {
      require(Objects.equals(frame.debugFixtureDigest(),debugRead == null ? null : debugRead.fixtureDigest()));
      if (debugRead != null) require(debugRead.observedMillis() >= frame.observedMillis() && debugRead.observedMillis() < deadlineMillis);
      confirmed(target,frame,confirmedStateSeq);
      ids(attemptId);
      require(attemptNo >= 1 && attemptNo <= frame.maxAttempts()
          && deadlineMillis > frame.observedMillis() && deadlineMillis <= frame.deadlineMillis());
    }
  }

  public record Outcome(String requestId, String attemptId, String sessionId, String branchId,
      long ownerEpoch, String status, String result) {
    public Outcome {
      ids(requestId,attemptId,sessionId,branchId);
      require(ownerEpoch > 0 && Set.of("SUCCESS","FAILED","TIMEOUT","CANCELLED","UNKNOWN").contains(status));
      if ("SUCCESS".equals(status)) bounded(result);
      else require(result == null);
    }
  }

  /** B 固定已接受的物理尝试及其原始归属，重建后继续使用同一摘要。 */
  public record ResultFrame(String startFrameDigest,long stateSeq,Outcome original,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long observedMillis) {
    public ResultFrame(String startFrameDigest,long stateSeq,Outcome original) { this(startFrameDigest,stateSeq,original,null); }
    public ResultFrame {
      new PackageDigest(startFrameDigest);
      Objects.requireNonNull(original);
      require(observedMillis == null || observedMillis >= 0);
      require(stateSeq >= 2 && stateSeq < Long.MAX_VALUE && !"UNKNOWN".equals(original.status()));
    }
    public String digest() { return hash("async-result-frame-v1",this); }
  }

  public record Complete(Target target, StartFrame frame, Outcome outcome, long confirmedStateSeq,
      String outcomeFrameDigest, ResultFrame resultFrame) {
    public Complete {
      confirmed(target,frame,confirmedStateSeq);
      require((frame.debugFixtureDigest() != null) == (resultFrame.observedMillis() != null));
      var original = resultFrame.original();
      require(resultFrame.digest().equals(outcomeFrameDigest) && resultFrame.startFrameDigest().equals(frame.digest())
          && resultFrame.stateSeq() == frame.stateSeq()+1 && resultFrame.stateSeq() == confirmedStateSeq
          && original.requestId().equals(outcome.requestId()) && original.attemptId().equals(outcome.attemptId())
          && original.status().equals(outcome.status()) && Objects.equals(original.result(),outcome.result()));
      require(frame.requestId().equals(outcome.requestId()) && target.sessionId().equals(outcome.sessionId())
          && target.branchId().equals(outcome.branchId()) && target.ownerEpoch() == outcome.ownerEpoch());
    }
  }

  public record EndFrame(String requestId, String startFrameDigest, long stateSeq, long settledCursor,
      List<String> events, Map<String,String> state, String outcomeFrameDigest) {
    public EndFrame {
      ids(requestId);
      new PackageDigest(startFrameDigest);
      new PackageDigest(outcomeFrameDigest);
      require(stateSeq > 2 && settledCursor > 0);
      events = List.copyOf(events);
      require(events.size() <= SampleRound.MAX_OUTPUTS
          && events.stream().mapToLong(StrictAsyncWork::size).sum() <= SampleRound.MAX_EVENT_BYTES);
      state = snapshot(state);
    }
    public String digest() { return hash("async-end-frame-v1",this); }
  }

  /** 被调度的本地事件须来自原 A 帧的真实代次。持久库另验证该代至今有效和前驱已确认。 */
  public record TimerWork(Target target, StartFrame registration, ExecutionRound.Timer timer, long watermarkMillis,
      long previousStateSeq, String previousFrameDigest, Map<String,String> state,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long observedMillis) {
    public TimerWork(Target target,StartFrame registration,ExecutionRound.Timer timer,long watermarkMillis,
        long previousStateSeq,String previousFrameDigest,Map<String,String> state) {
      this(target,registration,timer,watermarkMillis,previousStateSeq,previousFrameDigest,state,null);
    }
    public TimerWork {
      require((registration.debugFixtureDigest()!=null)==(observedMillis!=null));
      if (observedMillis!=null) require(observedMillis>=registration.observedMillis());
      confirmed(target,registration,previousStateSeq);
      new PackageDigest(previousFrameDigest);
      require(previousStateSeq > registration.stateSeq()+1 && previousStateSeq < Long.MAX_VALUE
          && !timer.dueTime().instant().isAfter(java.time.Instant.ofEpochMilli(watermarkMillis))
          && registration.timerChanges().contains(new ExecutionFrame.TimerChange(ExecutionFrame.TimerAction.REGISTER,timer)));
      state = snapshot(state);
    }
  }

  public record TimerFrame(String registrationDigest, ExecutionRound.Timer timer, long stateSeq,
      String previousFrameDigest, List<String> events, Map<String,String> state) {
    public TimerFrame {
      new PackageDigest(registrationDigest);
      new PackageDigest(previousFrameDigest);
      Objects.requireNonNull(timer);
      require(stateSeq > 3);
      events = List.copyOf(events);
      require(events.size() <= SampleRound.MAX_OUTPUTS && events.stream().mapToLong(StrictAsyncWork::size).sum() <= SampleRound.MAX_EVENT_BYTES);
      state = snapshot(state);
    }
    public String digest() { return hash("async-timer-frame-v1",this); }
  }

  public static String requestId(String scope,String stage,String unit,String node,String delivery,long inputSeq) {
    return "request-" + hash("strict-async-request-v1", List.of(scope,stage,unit,node,delivery,inputSeq)).substring(7);
  }

  private static void confirmed(Target target, StartFrame frame, long frontier) {
    require(target.unitId().equals(frame.unitId()) && target.stageId().equals(frame.stageId()) && frontier >= frame.stateSeq());
  }

  private static void basis(long inputSeq, long previous, String digest, String event,
      long observed, long deadline, int attempts) {
    new PackageDigest(digest);
    bounded(event);
    require(inputSeq > 0 && previous >= 0 && previous < Long.MAX_VALUE - 2 && observed >= 0 && deadline > observed
        && attempts > 0 && attempts <= 16);
  }

  private static Map<String,String> snapshot(Map<String,String> state) {
    require(state.size() <= 16);
    var sorted = new TreeMap<String,String>();
    state.forEach((k,v) -> { ids(k); bounded(v); sorted.put(k,v); });
    require(sorted.values().stream().mapToLong(StrictAsyncWork::size).sum() <= 65_536);
    return Collections.unmodifiableMap(sorted);
  }

  private static int size(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }
  private static void bounded(String value) { require(value != null && size(value) <= VALUE_BYTES); }
  private static void ids(String... values) { for (var value : values) new Identity(value); }
  private static String hash(String domain,Object value) { return SampleRound.hash(domain + "\n" + WorkerPreparationCodec.write(value)); }
  private static void require(boolean condition) {
    if (!condition) throw new IllegalArgumentException("STRICT_ASYNC_WORK_INVALID");
  }
}
