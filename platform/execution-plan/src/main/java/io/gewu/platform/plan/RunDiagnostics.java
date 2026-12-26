package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Progress;
import java.util.*;

/** 固定 Worker 会话的只读接口。概况没有业务值，只有限时取样请求可以携带原输入。 */
public final class RunDiagnostics {
  private RunDiagnostics() {}

  public record Query(SamplingActivation.Ack activation, String groupId, String nodeId, String eventId) {
    public Query {
      Objects.requireNonNull(activation);
      if (groupId != null || nodeId != null || eventId != null) {
        new Identity(groupId);
        new Identity(nodeId);
        new Identity(eventId);
      }
    }
  }

  public enum State { VALID, RECOVERED, EXPIRED, MISSING, INVALIDATED }

  public record Member(String assetId, State state, String lastValidAt, String invalidReason) {
    public Member {
      new Identity(assetId);
      Objects.requireNonNull(state);
      if (lastValidAt != null) java.time.Instant.parse(lastValidAt);
      if (state == State.INVALIDATED) new Identity(invalidReason);
      else if (invalidReason != null) throw new IllegalArgumentException("INVALID_MEMBER_REASON");
    }
  }

  /** 同一对象组的最近已确认批。观测有效期不随轮询延长。 */
  public record Frame(Permit owner, Boundary head, String groupId, String eventId, String nodeId,
                      long observedAt, long validUntil, List<Member> members,
                      Long nextDueAt, List<Progress> deliveries, boolean sampleAvailable) {
    public Frame {
      new Identity(groupId);
      new Identity(eventId);
      new Identity(nodeId);
      members = List.copyOf(members);
      deliveries = List.copyOf(deliveries);
      var key = owner.partition();
      if (!key.equals(head.partition()) || head.commitSeq() < 1 || observedAt < 0 || validUntil <= observedAt
          || members.size() > 1024 || members.stream().map(Member::assetId).distinct().count() != members.size()
          || deliveries.size() > 128 || deliveries.stream().map(p -> p.delivery().effectId()).distinct().count() != deliveries.size()
          || (nextDueAt != null && (nextDueAt <= observedAt || !deliveries.isEmpty()))) {
        throw new IllegalArgumentException("INVALID_DIAGNOSTIC_FRAME");
      }
      for (var progress : deliveries) {
        var result = progress.delivery().result();
        if (!key.runScope().equals(result.runScope()) || !key.spaceId().equals(result.spaceId()))
          throw new IllegalArgumentException("INVALID_DIAGNOSTIC_TARGET");
      }
    }
  }

  public record Report(SamplingActivation.Ack activation, List<Frame> frames, SamplingTrial.Row sample) {
    public Report {
      frames = List.copyOf(frames);
      if (frames.size() > 128 || frames.stream().map(Frame::groupId).distinct().count() != frames.size())
        throw new IllegalArgumentException("INVALID_DIAGNOSTIC_GROUP");
    }
  }
}
