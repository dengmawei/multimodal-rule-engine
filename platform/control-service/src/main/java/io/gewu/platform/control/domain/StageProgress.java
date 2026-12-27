package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.contracts.RuntimeDelivery;
import io.gewu.platform.contracts.RuntimeWindow;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.Context;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.IngressBranch;
import java.util.*;

/** 同一分区观察时刻的六段证据。各队列单位不同，不用提交帧数减外发笔数。概况不含读数或载荷引用。 */
public record StageProgress(Window window, Source source, Compute compute, Timers timers,
                            Projection projection, List<Destination> targets, Backup backup) {
  public enum Signal {
    MISSING_EVIDENCE("缺少有效输入"), WAITING("等待业务时间或可信进度"),
    NOT_COMMITTED("计算未提交"), COMMIT_UNKNOWN("计算提交待查证"), DELIVERY_UNKNOWN("外发回执未知"),
    SOURCE_LAG("来源待接管"), COMPUTE_LAG("计算队列待处理"), TIMER_DUE("定时动作已到期"),
    PROJECTION_LAG("投影落后"), UNSCANNED("交付责任待扫描"), DELIVERY_LAG("目标待确认"), BACKUP_LAG("备份待核对");

    private final String description;
    Signal(String description) { this.description = description; }
    public String description() { return description; }
  }

  public record Window(Context context, Branch branch, State state, Long cutoffMillis,
                       Long trustedThroughMillis, Commit computation, List<Target> attempts) {
    public Window {
      List.of(context, branch, state, computation);
      attempts = List.copyOf(attempts);
      require(attempts.size() <= 128 && (branch == Branch.TIMELY) == (cutoffMillis != null)
          && (cutoffMillis == null || cutoffMillis >= context.endMillis())
          && (attempts.isEmpty() || computation == Commit.COMMITTED)
          && (computation != Commit.COMMITTED || state == State.FINAL));
      if (state == State.FINAL) {
        require(branch == Branch.TIMELY ? cutoffMillis <= context.observedAtMillis()
            : trustedThroughMillis != null && trustedThroughMillis >= context.endMillis());
      }
      var bindings = new HashSet<List<String>>();
      for (var attempt : attempts) {
        var ref = attempt.original();
        require(context.graph().spaceId().equals(ref.spaceId()) && context.runId().equals(ref.runId())
            && bindings.add(List.of(ref.targetId(), ref.bindingRevision()))
            && (attempt.confirmedAtMillis() == null || attempt.confirmedAtMillis() <= context.observedAtMillis()));
      }
    }

    public static Window of(WorkbenchObservation evidence) {
      return new Window(evidence.context(), evidence.branch(), evidence.result().state(), evidence.cutoffMillis(),
          evidence.trustedThroughMillis(), evidence.computation(), evidence.targets());
    }
  }

  /** 未测量保留 null。接管位置为下一位置，阻塞设备即使空闲也不能被其他设备的水位代替。 */
  public record Lane(int partition, String deviceId, long next, Long firstReceivedAtMillis,
                     Long progressMillis, boolean idle, boolean blocking) {
    public Lane {
      new Identity(deviceId);
      require(partition >= 0 && next >= 0);
    }
  }

  public record Lag(long items, Long bytes, Long oldestMillis) {
    public Lag {
      require(items >= 0 && (bytes == null || bytes >= 0) && (oldestMillis == null || oldestMillis >= 0));
    }
  }

  public record Source(String spaceId, String instanceId, String streamId, String streamRevision,
                       String parserRevision, String branchId, String subjectId, RuntimeWindow.Policy policy,
                       List<Lane> lanes, Lag lag) {
    public Source {
      List.of(spaceId, instanceId, streamId, branchId, subjectId).forEach(Identity::new);
      new Revision(streamRevision);
      new Revision(parserRevision);
      Objects.requireNonNull(policy);
      lanes = List.copyOf(lanes);
      require(!lanes.isEmpty() && lanes.size() <= 256);
    }

    public static Source from(IngressBranch branch, List<Lane> positions, Lag lag) {
      var stream = branch.stream();
      var expected = new HashSet<IngressBranch.Lane>();
      branch.inputs().forEach(input -> expected.add(input.lane()));
      for (var lane : positions)
        require(expected.remove(new IngressBranch.Lane(lane.partition(), new Identity(lane.deviceId()))));
      require(expected.isEmpty());

      return new Source(stream.spaceId().value(), stream.sourceInstanceId().value(), stream.streamId().value(),
          stream.streamRevision().value(), stream.parserRevision().value(), branch.branchId().value(),
          branch.subject().value(), branch.policy(), positions, lag);
    }
  }

  /** 计算头来自权威日志。待决前驱与明确未提交分开；交付扫描、检查点和投影只描述同分区前缀。 */
  public record Compute(String spaceId, String runId, String version, String stageId, String partitionId,
                        String ownerEpoch, long committed, Long unresolved, Lag queue,
                        Long readyNanos, Long computeNanos, Long commitNanos) {
    public Compute {
      List.of(spaceId, runId, version, stageId, partitionId).forEach(Identity::new);
      new Revision(ownerEpoch);
      require(committed >= 0 && (unresolved == null || unresolved > committed && unresolved - committed == 1)
          && (readyNanos == null || readyNanos >= 0) && (computeNanos == null || computeNanos >= 0)
          && (commitNanos == null || commitNanos >= 0));
    }

    public static Compute from(RuntimeCommit.Authority authority, Lag queue,
                               Long readyNanos, Long computeNanos, Long commitNanos) {
      var head = authority.head();
      var key = head.partition();
      var pending = authority.unresolved();
      require(pending == null || key.equals(pending.partition()));

      return new Compute(key.spaceId().value(), key.runScope().value(), key.version().value(),
          key.stageId().value(), key.partitionId().value(), Long.toString(authority.ownerEpoch()), head.commitSeq(),
          pending == null ? null : pending.commitSeq(), queue, readyNanos, computeNanos, commitNanos);
    }
  }

  public record Timers(int pending, int due, Long nextEventMillis, Long nextClockMillis) {
    public Timers { require(due >= 0 && pending >= due); }

    /** 仅统计已提交工作集中的当前登记，不推进时钟或触发回调。 */
    public static Timers from(List<RuntimeCommit.Action> actions, Long trustedThroughMillis, long clockMillis) {
      int due = 0;
      Long event = null, clock = null;
      for (var action : actions) {
        if (action.due(action.generation(), trustedThroughMillis, clockMillis)) due++;
        if (action.domain() == RuntimeWindow.Domain.EVENT_TIME) {
          if (event == null || event > action.dueMillis()) event = action.dueMillis();
        } else if (clock == null || clock > action.dueMillis()) clock = action.dueMillis();
      }
      return new Timers(actions.size(), due, event, clock);
    }
  }

  public record Projection(Long applied, Long checkpoint, Long scanned) {
    public static Projection from(Boundary head, Boundary applied, Boundary checkpoint, Boundary scanned) {
      return new Projection(prefix(head, applied), prefix(head, checkpoint), prefix(head, scanned));
    }

    private static Long prefix(Boundary head, Boundary position) {
      if (position == null) return null;
      require(head.partition().equals(position.partition()) && position.commitSeq() <= head.commitSeq()
          && (head.commitSeq() != position.commitSeq() || head.equals(position)));
      return position.commitSeq();
    }
  }

  public record Destination(String targetId, String bindingRevision, Lag backlog,
                            long inFlight, long unknown, long confirmed) {
    public Destination {
      new Identity(targetId);
      new Revision(bindingRevision);
      require(confirmed >= 0 && unknown >= 0 && unknown <= inFlight && inFlight <= backlog.items());
    }
  }

  /** 按已提交的原帧核对责任，外发确认不修改计算头或原事件。 */
  public static Target attempt(RuntimeCommit frame, RuntimeCommit.Lookup proof, RuntimeDelivery delivery) {
    new RuntimeJsonCodec().requireDelivery(frame, proof, delivery);
    var partition = delivery.committed().partition();
    var binding = delivery.target();
    var ref = new AttemptRef(partition.spaceId().value(), partition.runScope().value(), binding.targetId().value(),
        binding.bindingVersion().value(), delivery.effectId().value(), delivery.attemptId().value());
    var receipt = delivery.confirmation();
    return new Target(ref, receipt == null ? Delivery.UNKNOWN : Delivery.CONFIRMED,
        receipt == null ? null : receipt.confirmedAtMillis(), Math.toIntExact(delivery.attemptNo()),
        receipt == null ? Permission.LOOKUP_ATTEMPT : Permission.NONE);
  }

  public record Backup(BackupObservation observation, Lag lag) {
    public Backup { Objects.requireNonNull(observation); }
  }

  public StageProgress {
    targets = List.copyOf(targets);
    var context = window.context();
    require(context.graph().spaceId().equals(compute.spaceId()) && context.runId().equals(compute.runId())
        && targets.size() <= 128);
    if (source != null) {
      require(context.graph().spaceId().equals(source.spaceId()) && context.sourceId().equals(source.instanceId())
          && (window.branch() == Branch.TIMELY) == (source.policy() == RuntimeWindow.Policy.TIMELY));
    }
    if (projection != null) {
      for (var prefix : Arrays.asList(projection.applied(), projection.checkpoint(), projection.scanned()))
        require(prefix == null || prefix >= 0 && prefix <= compute.committed());
    }
    if (backup != null) {
      var query = backup.observation().query();
      require(context.graph().spaceId().equals(query.spaceId()) && context.sourceId().equals(query.sourceInstanceId())
          && backup.observation().observedAt() <= context.observedAtMillis());
    }
    var bindings = new HashSet<List<String>>();
    for (var target : targets) require(bindings.add(List.of(target.targetId(), target.bindingRevision())));
  }

  /** 缺输入、主动等待、明确未提交和未知回执可与其他阶段积压并存。未观测不能解释成已清偿。 */
  public Set<Signal> signals() {
    var result = EnumSet.noneOf(Signal.class);
    if (window.state() == State.MISSING || window.state() == State.EXPIRED) result.add(Signal.MISSING_EVIDENCE);
    if (window.state() == State.WAITING) result.add(Signal.WAITING);
    if (window.computation() == Commit.NOT_COMMITTED) result.add(Signal.NOT_COMMITTED);
    if (compute.unresolved() != null) result.add(Signal.COMMIT_UNKNOWN);
    if (source != null && behind(source.lag())) result.add(Signal.SOURCE_LAG);
    if (behind(compute.queue())) result.add(Signal.COMPUTE_LAG);
    if (timers != null && timers.due() > 0) result.add(Signal.TIMER_DUE);
    if (projection != null) {
      if (projection.applied() != null && projection.applied() < compute.committed()) result.add(Signal.PROJECTION_LAG);
      if (projection.scanned() != null && projection.scanned() < compute.committed()) result.add(Signal.UNSCANNED);
    }
    if (window.attempts().stream().anyMatch(t -> t.receipt() == Delivery.UNKNOWN)
        || targets.stream().anyMatch(t -> t.unknown() > 0)) result.add(Signal.DELIVERY_UNKNOWN);
    if (targets.stream().anyMatch(t -> behind(t.backlog()))) result.add(Signal.DELIVERY_LAG);
    if (backup != null && (behind(backup.lag()) || backup.observation().state() == BackupObservation.State.RETRYING
        || backup.observation().state() == BackupObservation.State.CONFLICT)) result.add(Signal.BACKUP_LAG);
    return result;
  }

  private static boolean behind(Lag lag) { return lag != null && lag.items() > 0; }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("STAGE_PROGRESS_MISMATCH");
  }
}
