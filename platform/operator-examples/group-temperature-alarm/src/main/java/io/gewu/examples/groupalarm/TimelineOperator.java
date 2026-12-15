package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.TreeSet;

import static io.gewu.platform.contracts.ValueType.Primitive.INT64;

/** 帧内统一提交待结算点、业务状态、下一次唤醒及输出。每个 Unit 只复用一个定时器槽。 */
abstract class TimelineOperator implements Operator, TimerAware, WatermarkAware {
  private static final String AGENDA = "timeline-agenda";
  private static final String POINT = "timeline-point";
  private static final Identity TICK = new Identity("timeline-tick");
  private static final int MAX_OPEN_POINTS = 128;
  final ResolvedNode node;
  final OperatorContext context;

  TimelineOperator(ResolvedNode node, OperatorContext context) {
    this.node = node;
    this.context = context;
  }

  static List<StateDescriptor> pointStates(Identity node, ValueType pointType) {
    return List.of(state(node, AGENDA, new ValueType.ArrayType(INT64), null, 8_192),
        state(node, POINT, pointType, INT64, 16_384));
  }

  static StateDescriptor state(Identity node, String name, ValueType value, ValueType namespace, long bytes) {
    return new StateDescriptor(node, name, StateDescriptor.Kind.VALUE, TemperatureContracts.GROUP, value, null, namespace,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(bytes, 1));
  }

  @Override public final void open() {}

  @Override public final void close() {}

  @Override public final void onWatermark(WatermarkEvent watermark, OutputCollector output) {
    // 宿主逐个提交符合本次水位线的定时器帧，再发布 W。水位线回调本身不跨过这些责任。
  }

  @Override public final void onTimer(TimerEvent timer, OutputCollector output) {
    long effectiveTime = ((Int64Value) timer.payload()).value();
    var agenda = agenda();
    if (!TICK.equals(timer.timerName()) || TemperatureRecords.millis(timer.dueTime()) != Math.incrementExact(effectiveTime)
        || !Long.valueOf(effectiveTime).equals(next(agenda))) {
      throw new IllegalStateException("TEMPERATURE_TIMELINE_TIMER_MISMATCH");
    }

    PublicValue pending = null;
    if (agenda.remove(effectiveTime)) {
      var point = point(effectiveTime);
      pending = point.read().value();
      point.clear();
      saveAgenda(agenda);
    }

    settle(effectiveTime, pending, output);
    schedule(agenda);
  }

  abstract void settle(long effectiveTime, PublicValue pending, OutputCollector output);

  abstract Long deadline();

  final long acceptedTime(InputEvent input) {
    long at = TemperatureRecords.millis(input.event().eventTime());
    var watermark = context.current().watermark();
    if (watermark != null && at < TemperatureRecords.millis(watermark)) {
      throw new IllegalArgumentException("TEMPERATURE_INPUT_ALREADY_SETTLED");
    }
    return at;
  }

  final StateAccess.ValueState point(long at) {
    return state(POINT).inNamespace(new Int64Value(at));
  }

  final void enqueue(long at, PublicValue value) {
    var agenda = agenda();
    if (agenda.add(at)) {
      if (agenda.size() > MAX_OPEN_POINTS) throw new IllegalStateException("TEMPERATURE_TIMELINE_PENDING_LIMIT");
      saveAgenda(agenda);
    }

    point(at).update(value);
    schedule(agenda);
  }

  final StateAccess.ValueState state(String name) {
    var declared = node.stateDescriptors().stream().filter(state -> state.stateName().equals(name)).findFirst().orElseThrow();
    return context.state().value(declared);
  }

  static PublicValue read(StateAccess.ValueState state) {
    var value = state.read();
    return value.present() ? value.value() : null;
  }

  private TreeSet<Long> agenda() {
    var ordered = new TreeSet<Long>();
    var stored = state(AGENDA).read();
    if (stored.present()) {
      ((ListValue) stored.value()).values().forEach(value -> ordered.add(((Int64Value) value).value()));
    }
    return ordered;
  }

  private void saveAgenda(TreeSet<Long> agenda) {
    var state = state(AGENDA);
    if (agenda.isEmpty()) {
      state.clear();
    } else {
      var instants = agenda.stream().map(at -> (PublicValue) new Int64Value(at)).toList();
      state.update(new ListValue(instants));
    }
  }

  private Long next(TreeSet<Long> agenda) {
    Long deadline = deadline();
    if (agenda.isEmpty()) return deadline;
    return deadline == null || agenda.first() <= deadline ? agenda.first() : deadline;
  }

  private void schedule(TreeSet<Long> agenda) {
    Long next = next(agenda);
    if (next == null) {
      context.timers().cancel(TICK);
    } else {
      // W 仅确认 t<W。等到 successor(t) 才同时裁决 t 的最后输入和已有期限。
      long due = Math.incrementExact(next);
      context.timers().register(TICK, TemperatureRecords.time(due), new Int64Value(next));
    }
  }
}
