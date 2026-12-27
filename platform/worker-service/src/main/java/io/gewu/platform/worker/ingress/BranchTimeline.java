package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.Lane;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.util.*;

/** 由运行入口串行持有。只在日志确认后安装来源状态，标记和报文沿同一目标队列传递。 */
public final class BranchTimeline {
  public enum Action { DATA, PROGRESS, IDLE, RESUME, CUTOFF }

  /** next 是控制记录所证明的 Kafka 前缀右端，序号从一开始，按设备和物理分区共同隔离。 */
  public record Proof(Lane lane, long sequence, long next, Long progressMillis) {}

  public record Control(DataStreamContract.StreamRef stream, Action action, List<Proof> proofs,
                        Identity branchId, Long windowEndMillis, Long plannedMillis) {
    public Control {
      List.of(stream, action);
      proofs = List.copyOf(proofs);
      if (action == Action.CUTOFF) {
        if (branchId == null || windowEndMillis == null || plannedMillis == null
            || plannedMillis < windowEndMillis || !proofs.isEmpty())
          throw new IllegalArgumentException("INGRESS_CUTOFF_INVALID");
      } else if (action == Action.DATA || branchId != null || windowEndMillis != null || plannedMillis != null
          || proofs.isEmpty() || proofs.stream().map(Proof::lane).distinct().count() != proofs.size()) {
        throw new IllegalArgumentException("INGRESS_PROOF_INVALID");
      }
    }
  }

  /** 宿主核验上游身份、原证明和当前许可。截止须核对冻结调度，禁止把静默或轮询空闲转为证明。 */
  @FunctionalInterface
  public interface Authority {
    void require(Subscription plan, Permit permit, Control control);
  }

  public record Position(Lane lane, long next, long sequence, boolean idle, Long progressMillis, Long maximumMillis,
                         Long lastOffset, Long firstReceivedAtMillis, Long lastControlAtMillis) {}

  public record Status(DataStreamContract.StreamRef stream, Identity branchId, Long closedThrough,
                       List<Position> positions, List<Lane> blocking) {}

  /** 仅 DATA 携带原文及运行协议读数。早关分支仍登记迟到，其他分支自行判断。 */
  public record Frame(Identity branchId, Identity subject, Action action, long takeoverSeq, long recordedAtMillis,
                      String source, String readingJson, List<Identity> points, Marker marker, Long closedThrough,
                      Long sourceProgressMillis,
                      List<Position> positions) {
    public Frame {
      points = List.copyOf(points);
      positions = List.copyOf(positions);
    }

    public static Frame decode(String payload) {
      return WorkerPreparationCodec.read(PartitionUpdate.decode(payload), Frame.class);
    }

    public Reading reading() {
      if (action != Action.DATA) throw new IllegalStateException("INGRESS_DATA_REQUIRED");
      return new RuntimeJsonCodec().read(readingJson, Reading.class);
    }

    /** 分支交接消息各自有序，计算身份仍从同一个原报采样组派生。 */
    public SamplingEvent sample() {
      var report = reading().report();
      var device = new SourceCatalog.DeviceKey(report.offset().source(), report.deviceId());
      var rule = new SamplingEvent.Rule(device, subject, SamplingEvent.Policy.PER_REPORT, Set.copyOf(points));
      return new SamplingEvent(1, rule, List.of(report));
    }

    public boolean late() {
      return action == Action.DATA && closedThrough != null && reading().report().timestampMillis() < closedThrough;
    }

    /** 来源违约与分支封闭是两项判断：其他必要设备尚未推进时，分支可能仍在等待。 */
    public boolean violatesProgress() {
      return action == Action.DATA && sourceProgressMillis != null
          && reading().report().timestampMillis() < sourceProgressMillis;
    }

    public boolean delayed() {
      return action == Action.CUTOFF && marker.recordedAtMillis() > marker.cutoffMillis();
    }
  }

  record Receipt(String source, long firstReceivedAtMillis, long takenAtMillis) {}
  record Recorded(Control control, long takenAtMillis) {}
  record Dispatch(IngressBranch branch, Frame frame) {}
  record Candidate(List<Dispatch> messages, Runnable install) {}

  static String encode(Object value) {
    return PartitionUpdate.encode(WorkerPreparationCodec.write(value).getBytes(UTF_8));
  }

  private record State(long sequence, boolean idle, Long progress, Long maximum,
                       Long offset, Long received, Long controlAt) {
    static final State INITIAL = new State(0, false, null, null, null, null, null);

    State received(Read read) {
      if (idle) throw new IllegalStateException("INGRESS_RESUME_REQUIRED");
      long sample = read.report.timestampMillis();
      return new State(sequence, false, progress, maximum == null ? sample : Math.max(maximum, sample),
          read.offset(), read.firstReceivedAtMillis, controlAt);
    }

    State advance(Action action, Proof proof, long at) {
      if (proof.sequence() != Math.incrementExact(sequence) || idle != (action == Action.RESUME)
          || (action == Action.PROGRESS) != (proof.progressMillis() != null))
        throw new IllegalStateException("INGRESS_CONTROL_ORDER");
      if (progress != null && action == Action.PROGRESS && progress > proof.progressMillis())
        throw new IllegalStateException("INGRESS_PROGRESS_REGRESSION");
      return new State(proof.sequence(), action == Action.IDLE,
          action == Action.PROGRESS ? proof.progressMillis() : progress, maximum, offset, received, at);
    }
  }

  private final Map<Lane, State> states = new HashMap<>();
  private final Map<Lane, IngressBranch> guarantees = new HashMap<>();
  private final Map<Lane, Map<Identity, List<Identity>>> consumers = new HashMap<>();
  private final Map<Identity, IngressBranch> branches = new LinkedHashMap<>();
  private final Map<Identity, Long> closed = new HashMap<>();
  private final Subscription plan;

  BranchTimeline(Subscription plan) {
    this.plan = plan;
    for (var branch : plan.branches()) {
      branches.put(branch.branchId(), branch);
      for (var input : branch.inputs()) {
        states.put(input.lane(), State.INITIAL);
        if (branch.policy() == Policy.STRICT) {
          var previous = guarantees.putIfAbsent(input.lane(), branch);
          if (previous != null && (previous.progress() != branch.progress()
              || previous.disorderMillis() != branch.disorderMillis()))
            throw new IllegalArgumentException("INGRESS_PROGRESS_CONFLICT");
        }
        consumers.computeIfAbsent(input.lane(), ignored -> new LinkedHashMap<>())
            .put(branch.branchId(), input.points());
      }
    }
  }

  Candidate data(Read read, long seq, long at) {
    var lane = new Lane(read.cursor.partition(), read.report.deviceId());
    var interested = consumers.get(lane);
    if (interested == null) {
      if (plan.subjects().containsKey(lane.device())) throw new IllegalStateException("INGRESS_ROUTE_VIOLATION");
      return new Candidate(List.of(), () -> {});
    }

    var guarantee = guarantees.get(lane);
    if (guarantee != null && guarantee.progress() == ProgressSource.BOUNDED_DISORDER
        && read.report.timestampMillis() > read.firstReceivedAtMillis)
      throw new IllegalArgumentException("INGRESS_FUTURE_SAMPLE");

    var state = states.get(lane).received(read);
    var messages = new ArrayList<Dispatch>();
    for (var id : interested.keySet()) {
      var branch = branches.get(id);
      // 解析契约要求整报所有声明点齐全，分支已在准入时核对点集，不能逐点再触发。
      var reading = new Reading(RuntimeMessage.VERSION, branch.branchId(), read.report, TimeSource.SAMPLE,
          read.firstReceivedAtMillis, at, seq, lane.partition(), 0, branch.validForMillis());
      var frame = new Frame(id, branch.subject(), Action.DATA, seq, at, read.source,
          new RuntimeJsonCodec().write(reading), interested.get(id), null, closed.get(id), state.progress, List.of());
      messages.add(new Dispatch(branch, frame));
    }
    return new Candidate(messages, () -> states.put(lane, state));
  }

  Candidate control(Control command, long seq, long at, Map<Integer, Long> next) {
    if (!command.stream().equals(plan.key().stream().ref()))
      throw new IllegalArgumentException("INGRESS_SOURCE_MISMATCH");

    var updates = new HashMap<Lane, State>();
    var affected = new LinkedHashSet<Identity>();
    if (command.action() == Action.CUTOFF) {
      var branch = branches.get(command.branchId());
      Long previous = closed.get(command.branchId());
      if (branch == null || branch.policy() != Policy.TIMELY || command.plannedMillis() > at
          || previous != null && command.windowEndMillis() <= previous)
        throw new IllegalStateException("INGRESS_CUTOFF_ORDER");
      affected.add(branch.branchId());
    }

    for (var proof : command.proofs()) {
      var lane = proof.lane();
      var state = states.get(lane);
      if (state == null || next.get(lane.partition()) != proof.next())
        throw new IllegalStateException("INGRESS_PREFIX_MISMATCH");

      if (command.action() == Action.PROGRESS) requireProgress(guarantees.get(lane), state, proof);
      updates.put(lane, state.advance(command.action(), proof, at));
      affected.addAll(consumers.get(lane).keySet());
    }

    var advances = new HashMap<Identity, Long>();
    var messages = new ArrayList<Dispatch>();
    for (var id : affected) {
      var branch = branches.get(id);
      if (command.action() == Action.PROGRESS && branch.policy() == Policy.TIMELY) continue;
      var positions = positions(branch, updates, next);
      Long through = closed.get(id);
      Marker marker = null;
      if (command.action() == Action.CUTOFF) {
        through = command.windowEndMillis();
        marker = new Marker(seq, at, command.plannedMillis(), null);
      } else if (branch.policy() == Policy.STRICT) {
        Long minimum = minimum(positions);
        if (minimum != null && (through == null || minimum > through)) {
          through = minimum;
          marker = new Marker(seq, at, null, through);
        }
      }
      if (marker != null) advances.put(id, through);
      messages.add(new Dispatch(branch, new Frame(id, branch.subject(), command.action(), seq, at, null, null,
          List.of(), marker, through, null, positions)));
    }

    return new Candidate(messages, () -> {
      states.putAll(updates);
      closed.putAll(advances);
    });
  }

  private static void requireProgress(IngressBranch branch, State state, Proof proof) {
    if (branch == null) throw new IllegalArgumentException("INGRESS_PROGRESS_UNSUPPORTED");
    // 有界乱序只能取已可靠接管的本设备最大时刻减冻结承诺，不能借用同分区其他设备。
    if (branch.progress() == ProgressSource.BOUNDED_DISORDER
        && (state.maximum == null || !Objects.equals(proof.progressMillis(),
            Math.subtractExact(state.maximum, branch.disorderMillis()))))
      throw new IllegalArgumentException("INGRESS_DISORDER_PROOF_INVALID");
  }

  private List<Position> positions(IngressBranch branch, Map<Lane, State> updates, Map<Integer, Long> next) {
    return branch.inputs().stream().map(input -> {
      var lane = input.lane();
      var state = updates.getOrDefault(lane, states.get(lane));
      return new Position(lane, next.get(lane.partition()), state.sequence, state.idle,
          state.progress, state.maximum, state.offset, state.received, state.controlAt);
    }).toList();
  }

  private static Long minimum(List<Position> positions) {
    Long min = null;
    for (var p : positions) {
      if (p.idle()) continue;
      if (p.progressMillis() == null) return null;
      if (min == null || min > p.progressMillis()) min = p.progressMillis();
    }
    return min;
  }

  Status status(Identity id, Map<Integer, Long> next) {
    var branch = branches.get(id);
    if (branch == null) throw new IllegalArgumentException("INGRESS_UNKNOWN_BRANCH");
    var positions = positions(branch, Map.of(), next);
    var min = minimum(positions);
    var blocking = positions.stream().filter(p -> branch.policy() == Policy.STRICT
        && !p.idle() && Objects.equals(min, p.progressMillis())).map(Position::lane).toList();
    return new Status(branch.stream(), id, closed.get(id), positions, blocking);
  }
}
