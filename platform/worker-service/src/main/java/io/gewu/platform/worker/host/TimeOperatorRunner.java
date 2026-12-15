package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionFrame.*;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.TimeReplayBase;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Worker 执行事件时间轮次。候选帧之外没有持久副作用，失败直接放弃本轮工作集。 */
final class TimeOperatorRunner implements AutoCloseable {
  private final Identity scope;
  private final Identity keyDomain;
  private final TimeProfile profile;
  private final TimeStageOperators operators;
  private final EventRecordJsonCodec codec = new EventRecordJsonCodec();
  private boolean opened;
  private boolean closing;
  private boolean closed;

  TimeOperatorRunner(Identity scope, ResolvedNode node, String inputPort, EventContract inputContract,
      OperatorFactory factory) {
    this(scope, node.requirements().partition().keyDomain(), TimeProfile.POINT_EVENT_TIME_MS_V1,
        singleton(node, inputPort, inputContract, factory));
    try {
      open();
    } catch (RuntimeException | Error failure) {
      try { close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  TimeOperatorRunner(Identity scope, Identity keyDomain, List<OperatorBinding> chain) {
    this(scope, keyDomain, TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1, chain);
  }

  TimeOperatorRunner(Identity scope, Identity keyDomain, TimeProfile profile, List<OperatorBinding> chain) {
    this.scope = Objects.requireNonNull(scope);
    this.keyDomain = Objects.requireNonNull(keyDomain);
    this.profile = profile;
    this.operators = new TimeStageOperators(scope, profile, chain);
  }

  private static List<OperatorBinding> singleton(ResolvedNode node, String inputPort, EventContract inputContract,
      OperatorFactory factory) {
    if (node.outputContracts().size() != 1) {
      throw new IllegalArgumentException("WORKER_TIME_OPERATOR_CONTRACT_UNSUPPORTED");
    }
    return List.of(new OperatorBinding(node, new Identity(inputPort), inputContract,
        new Identity(node.outputContracts().keySet().iterator().next()), Map.of(), factory));
  }

  record OperatorBinding(ResolvedNode node, Identity inputPort, EventContract inputContract, Identity outputPort,
      Map<Identity, ResourceSnapshot> resources, OperatorFactory factory) {
    OperatorBinding {
      List.of(node, inputPort, inputContract, outputPort, factory);
      resources = Map.copyOf(resources);
    }
  }

  synchronized void open() {
    if (opened || closing) throw new IllegalStateException("WORKER_TIME_STAGE_OPEN_INVALID");
    operators.open();
    opened = true;
  }

  record Snapshot(FrameRef head, Map<StateKey, StateChange> values, ManagedTimerService.Snapshot timers, Progress progress) {
    Snapshot {
      values = Map.copyOf(values);
      Objects.requireNonNull(timers);
    }

    static Snapshot empty() { return new Snapshot(null, Map.of(), ManagedTimerService.Snapshot.empty(), null); }

    Snapshot apply(ExecutionFrame frame) {
      return apply(frame, null);
    }

    Snapshot apply(ExecutionFrame frame, ResolvedNode node) {
      if (!Objects.equals(head, frame.round().predecessor())) throw new IllegalStateException("WORKER_TIME_FRAME_GAP");
      var next = new HashMap<>(values);
      var touched = new HashSet<StateKey>();
      for (var change : frame.stateChanges()) {
        var address = node == null ? change.key() : ManagedValueState.restoredKey(node, change.key());
        if (!touched.add(address)) throw new IllegalStateException("WORKER_STATE_NAMESPACE_DUPLICATE");
        if (change.value() == null) next.remove(address);
        else next.put(address, change);
      }
      return new Snapshot(frame.reference(), next, timers.apply(frame.timerChanges()), frame.progress());
    }
  }

  Snapshot restore(List<ExecutionFrame> history) {
    return restore(null, history);
  }

  Snapshot restore(TimeReplayBase base, List<ExecutionFrame> history) {
    var state = base == null ? Snapshot.empty() : restoreBase(base);
    return extend(state, history);
  }

  Snapshot extend(Snapshot state, List<ExecutionFrame> history) {
    for (var frame : history) {
      if (frame.timerChanges().stream().anyMatch(change -> !operators.ownsTimer(change.timer().nodeId()))) {
        throw new IllegalStateException("WORKER_TIMER_SNAPSHOT_INVALID");
      }
      state = state.apply(frame, operators.stateOwner());
    }
    return state;
  }

  private Snapshot restoreBase(TimeReplayBase base) {
    var cells = new HashMap<StateKey, StateChange>();
    for (var state : base.values()) {
      var key = ManagedValueState.restoredKey(operators.stateOwner(), state.key());
      if (cells.putIfAbsent(key, state) != null) {
        throw new IllegalStateException("WORKER_STATE_NAMESPACE_DUPLICATE");
      }
    }
    var timers = new HashMap<ManagedTimerService.Key, ManagedTimerService.Slot>();
    for (var cell : base.timers()) {
      if (!operators.ownsTimer(cell.timer().nodeId())) throw new IllegalStateException("WORKER_TIMER_SNAPSHOT_INVALID");
      timers.put(ManagedTimerService.Key.of(cell.timer()), new ManagedTimerService.Slot(cell.timer(), cell.active()));
    }
    return new Snapshot(base.anchor().reference(), cells, new ManagedTimerService.Snapshot(timers), base.anchor().progress());
  }

  synchronized ExecutionFrame execute(Binding authorized, PublicValue businessKey, ExecutionRound round, Snapshot durable,
      TimestampValue safeTarget, List<LaneProgress> inputProgress) {
    return execute(authorized, businessKey, round, durable, safeTarget, inputProgress, null);
  }

  synchronized ExecutionFrame execute(Binding authorized, PublicValue businessKey, ExecutionRound round, Snapshot durable,
      TimestampValue safeTarget, List<LaneProgress> inputProgress, TimestampValue terminalBoundary) {
    return execute(authorized, businessKey, round, durable, safeTarget, inputProgress, terminalBoundary, terminalBoundary);
  }

  synchronized ExecutionFrame execute(Binding authorized, PublicValue businessKey, ExecutionRound round, Snapshot durable,
      TimestampValue safeTarget, List<LaneProgress> inputProgress, TimestampValue terminalBoundary, TimestampValue timerCutoff) {
    requireAuthority(authorized, businessKey, round, durable);
    var state = new ManagedValueState(operators.stateOwner(), durable.values());
    var timers = new ManagedTimerService(durable.timers());
    var progress = durable.progress();
    var outputs = new ArrayList<Emission>();

    switch (round.kind()) {
      case DATA -> {
        if (progress != null && (progress.pending() != null || progress.finalized())) {
          throw new IllegalStateException("WORKER_TIME_UNIT_WAITING_FOR_PROGRESS");
        }
        var event = codec.decode(round.input().eventPayload());
        if (!event.entityKey().equals(businessKey)) throw new IllegalArgumentException("WORKER_TIME_EVENT_KEY_MISMATCH");
        var watermark = progress == null ? null : progress.published();
        if (profile.isLate(event.eventTime(), watermark)) {
          // 迟到路径由入口审计后结算，不能先调用算子再丢弃输出。
          throw new IllegalStateException("WORKER_TIME_LATE_INPUT_REQUIRES_DISCARD");
        }
        operators.invoke(businessKey, round, progress, OperatorContext.Kind.EVENT, state, timers, outputs, event);
      }
      case WATERMARK -> {
        // 只使用入口核对全部相关分片后的目标，不能直接把某一分片的 W 当作阶段进度。
        if (safeTarget != null) progress = UnitTimeProgress.begin(progress, safeTarget);
      }
      case WATERMARK_CALLBACK -> {
        var target = round.control().targetTime();
        progress = UnitTimeProgress.afterCallback(progress, target);
        operators.invoke(businessKey, round, progress, OperatorContext.Kind.WATERMARK, state, timers, outputs, null);
      }
      case TIMER -> {
        if (progress == null || progress.step() != WatermarkStep.TIMERS_PENDING || progress.pending() == null
            || !operators.ownsTimer(round.timer().nodeId())) {
          throw new IllegalStateException("WORKER_TIMER_WITHOUT_PENDING_WATERMARK");
        }
        timers.consume(round.timer(), profile.timerBoundary(progress.pending(), timerCutoff));
        operators.invoke(businessKey, round, progress, OperatorContext.Kind.TIMER, state, timers, outputs, null);
      }
      case PUBLISH_WATERMARK -> {
        var target = round.control().targetTime();
        progress = UnitTimeProgress.publish(progress, target, timers, timerCutoff);
        var port = operators.outputPort();
        outputs.add(new Emission(TimeStageOperators.effectId(round, port.value(), 0), port, OutputKind.WATERMARK, target, null));
      }
      case INPUT_IDLE, INPUT_RESUME, INPUT_END -> {
        if (round.kind() == ExecutionRound.Kind.INPUT_END && !operators.supportsBoundedEnd()
            && operators.requiresContinuousInput()) {
          throw new IllegalStateException("WORKER_CONTINUOUS_INPUT_END_UNSUPPORTED");
        }
        if (progress != null && progress.pending() != null) {
          throw new IllegalStateException("WORKER_TIME_UNIT_WAITING_FOR_PROGRESS");
        }
        if (safeTarget != null) {
          progress = UnitTimeProgress.begin(progress, safeTarget);
          if (terminalBoundary != null) progress = UnitTimeProgress.afterCallback(progress, safeTarget);
        }
      }
      case FINALIZE -> {
        var end = round.control().analysisEnd();
        var publication = round.control().targetTime();
        UnitTimeProgress.publish(progress, publication, timers, end);
        var published = progress.published();
        operators.invoke(businessKey, round, progress, OperatorContext.Kind.INPUT_END, state, timers, outputs, null);
        progress = new Progress(published, null, WatermarkStep.NONE, end, publication, true);
        var port = operators.outputPort();
        outputs.add(new Emission(TimeStageOperators.effectId(round, port.value(), outputs.size()),
            port, OutputKind.INPUT_END, null, null));
      }
    }
    long next = durable.head() == null ? 1 : Math.incrementExact(durable.head().stateSeq());
    return ExecutionFrame.of(round, next, state.changes(), timers.changes(), inputProgress, progress, outputs);
  }

  private void requireAuthority(Binding authorized, PublicValue key, ExecutionRound round, Snapshot durable) {
    if (!opened || closing || closed || !authorized.equals(round.binding()) || !scope.equals(authorized.runScope())
        || profile != TimeProfile.require(authorized.timeProfile())
        || !Objects.equals(durable.head(), round.predecessor())) {
      throw new IllegalStateException("WORKER_TIME_AUTHORITY_OR_PREDECESSOR_STALE");
    }
    String domain = keyDomain.value();
    String unit = InitialUnitPreparation.Unit.keyedUnitId(scope.value(), authorized.stageId().value(),
        domain, SampleState.key(domain, key));
    if (!unit.equals(authorized.unitId().value())) throw new IllegalArgumentException("WORKER_TIME_UNIT_KEY_MISMATCH");
  }

  @Override public synchronized void close() {
    if (closed) return;
    closing = true;
    // 禁止关闭失败后的回调，仍让资源栈重试同一个真实插件关闭动作。
    operators.close();
    closed = true;
  }
}
