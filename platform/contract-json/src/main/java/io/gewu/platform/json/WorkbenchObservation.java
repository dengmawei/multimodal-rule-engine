package io.gewu.platform.json;

import static io.gewu.platform.json.WorkbenchMessages.*;

import java.util.*;
import io.gewu.platform.contracts.Revision;

/** 只读窗口投影。运行侧决定贡献、可信进度和回执，页面不能从接管时间或另一目标推算。 */
public record WorkbenchObservation(
    Context context, Branch branch, Long cutoffMillis, Long trustedThroughMillis, Long finalizedAtMillis,
    Result result, List<Contribution> members, int expectedMembers, List<Sample> samples,
    Commit computation, List<Target> targets) {

  public enum Branch { TIMELY, COMPLETE }
  public enum State { FINAL, WAITING, EXPIRED, MISSING }
  public enum Completeness { AS_RECEIVED, VERIFIED, PENDING, PARTIAL, UNAVAILABLE }
  public enum Commit { NOT_OBSERVED, NOT_COMMITTED, COMMITTED }
  public enum Delivery { CONFIRMED, UNKNOWN }
  public enum Permission { LOOKUP_ATTEMPT, NONE }

  public record Result(State state, Completeness completeness, Double value, String unit, String reason,
                       String resultKey, String resultRevision) {
    public Result {
      text(unit);
      text(reason);
      require(state != null && completeness != null);
      if (state == State.FINAL) {
        require(value != null && Double.isFinite(value));
        ids(resultKey);
        new Revision(resultRevision);
        require(completeness != Completeness.PENDING && completeness != Completeness.UNAVAILABLE);
      } else {
        require(value == null && resultKey == null && resultRevision == null);
        require(completeness == (state == State.WAITING ? Completeness.PENDING : Completeness.UNAVAILABLE));
      }
    }
  }

  public record Sample(String eventId, String deviceId, long sampledAtMillis, long receivedAtMillis,
                       long takenOverAtMillis, long validUntilMillis, double value, boolean included,
                       String reason) {
    public Sample {
      ids(eventId, deviceId);
      text(reason);
      require(validUntilMillis > sampledAtMillis && receivedAtMillis <= takenOverAtMillis && Double.isFinite(value));
    }
  }

  public record Segment(String eventId, long startMillis, long endMillis) {
    public Segment {
      ids(eventId);
      require(startMillis < endMillis);
    }
  }

  public record Contribution(String deviceId, String objectId, String currentEventId, long coveredMillis,
                             double mean, List<Segment> segments) {
    public Contribution {
      ids(deviceId, objectId, currentEventId);
      segments = List.copyOf(segments);
      require(!segments.isEmpty() && coveredMillis > 0 && Double.isFinite(mean));
    }
  }

  public record AttemptRef(String spaceId, String runId, String targetId, String bindingRevision,
                           String effectId, String attemptId) {
    public AttemptRef {
      ids(spaceId, runId, targetId, effectId, attemptId);
      new Revision(bindingRevision);
    }
  }

  public record Target(AttemptRef original, Delivery receipt, Long confirmedAtMillis,
                       int sendCount, Permission allowedAction) {
    public Target {
      require(original != null && receipt != null && sendCount > 0 && allowedAction != null);
      require((receipt == Delivery.CONFIRMED) == (confirmedAtMillis != null));
      require(receipt == Delivery.UNKNOWN || allowedAction == Permission.NONE);
    }
  }

  public WorkbenchObservation {
    members = List.copyOf(members);
    samples = List.copyOf(samples);
    targets = List.copyOf(targets);
    require(branch != null && computation != null && expectedMembers > 0 && members.size() <= expectedMembers);
    boolean closed = result.state() == State.FINAL;
    require(closed == (finalizedAtMillis != null));
    if (closed) {
      require(finalizedAtMillis >= context.endMillis() && finalizedAtMillis <= context.observedAtMillis()
          && !members.isEmpty());
      require(members.size() == expectedMembers || result.completeness() == Completeness.PARTIAL);
    }

    // 截止和进度是两种封窗依据。满覆盖也不能替代完整分支的可信进度。
    if (branch == Branch.TIMELY) {
      require(cutoffMillis != null && cutoffMillis >= context.endMillis()
          && (!closed || cutoffMillis <= finalizedAtMillis) && result.completeness() != Completeness.VERIFIED);
    } else {
      require(cutoffMillis == null && result.completeness() != Completeness.AS_RECEIVED);
      if (closed) require(trustedThroughMillis != null && trustedThroughMillis >= context.endMillis());
    }

    var events = new HashMap<String, Sample>();
    for (var sample : samples) {
      require(events.put(sample.eventId(), sample) == null && sample.takenOverAtMillis() <= context.observedAtMillis());
      if (sample.included()) {
        require(sample.sampledAtMillis() < context.endMillis() && sample.validUntilMillis() > context.startMillis()
            && (cutoffMillis == null || sample.takenOverAtMillis() <= cutoffMillis)
            && (!closed || sample.takenOverAtMillis() <= finalizedAtMillis));
      }
    }
    var devices = new HashSet<String>();
    var objects = new HashSet<String>();
    for (var member : members) {
      require(devices.add(member.deviceId()) && objects.add(member.objectId()));
      var current = events.get(member.currentEventId());
      require(current != null && current.deviceId().equals(member.deviceId()));
      long last = context.startMillis();
      long coverage = 0;
      for (var segment : member.segments()) {
        var event = events.get(segment.eventId());
        require(event != null && event.included() && event.deviceId().equals(member.deviceId())
            && segment.startMillis() >= Math.max(last, event.sampledAtMillis())
            && segment.endMillis() <= Math.min(context.endMillis(), event.validUntilMillis()));
        last = segment.endMillis();
        coverage = Math.addExact(coverage, Math.subtractExact(last, segment.startMillis()));
      }
      require(coverage == member.coveredMillis());
    }

    // 计算提交独立于外发。只展示同一运行下各绑定的回执，缺少观测不构造失败记录。
    require(closed || computation != Commit.COMMITTED);
    require(targets.isEmpty() || computation == Commit.COMMITTED);
    var bindings = new HashSet<List<String>>();
    for (var target : targets) {
      var original = target.original();
      require(context.graph().spaceId().equals(original.spaceId()) && context.runId().equals(original.runId())
          && bindings.add(List.of(original.targetId(), original.bindingRevision())));
      if (target.confirmedAtMillis() != null)
        require(target.confirmedAtMillis() >= finalizedAtMillis && target.confirmedAtMillis() <= context.observedAtMillis());
    }
  }
}
