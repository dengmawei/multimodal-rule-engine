package io.gewu.examples.periodaggregate;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.examples.periodaggregate.PeriodAggregatePlanner.*;

/** 插件只维护每设备每窗口的业务摘要。计时、去重和输出交付由宿主负责。 */
public final class PeriodAggregateFactory implements OperatorFactory {
  @Override
  public Operator create(ResolvedNode node, OperatorContext context) {
    var windows = state(node, context, WINDOW_STATE);
    var slots = continuous(node.canonicalConfig()) ? new TimerSlots(state(node, context, TIMER_SLOTS)) : null;
    return new PeriodAggregate(context, windows, windowOrigin(node.canonicalConfig()), slots);
  }

  private static StateAccess.ValueState state(ResolvedNode node, OperatorContext context, String stateName) {
    var descriptor = node.stateDescriptors().stream().filter(state -> state.stateName().equals(stateName)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("PERIOD_STATE_DECLARATION_MISSING"));
    return context.state().value(descriptor);
  }

  private record PeriodAggregate(OperatorContext context, StateAccess.ValueState windows, long origin, TimerSlots slots)
      implements Operator, TimerAware, WatermarkAware {
    @Override public void open() {}
    @Override public void close() {}

    @Override
    public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      if (!event.quality().flags().contains("GOOD")) throw new IllegalArgumentException("PERIOD_SAMPLE_NOT_VALID");
      long start = windowStart(event.eventTime().instant().toEpochMilli());
      var state = windows.inNamespace(new Int64Value(start));
      var previous = state.read();
      var value = ((DecimalValue) event.payload().values().get("value")).value();
      if (!previous.present()) {
        // 同一窗只在首次有效采样注册。当前轮失败时由宿主同时放弃 timer 与累计。
        var name = slots == null ? timerName(start) : slots.reserve(start);
        context.timers().register(name, timestamp(Math.addExact(start, MINUTE_MILLIS)), new Int64Value(start));
        state.update(new Statistics(1, value, value, value).encode());
        return;
      }
      state.update(Statistics.decode((ObjectValue) previous.value()).add(value).encode());
    }

    @Override
    public void onTimer(TimerEvent timer, OutputCollector output) {
      long start = ((Int64Value) timer.payload()).value();
      var occupancy = slots == null ? null : slots.occupancy(timer.timerName(), start);
      boolean emitted = finish(start, Math.addExact(start, MINUTE_MILLIS), timer.dueTime(), false, output);
      if (occupancy != null) {
        if (!emitted) throw new IllegalStateException("PERIOD_TIMER_SLOT_WINDOW_MISSING");
        // 输出、统计清理和槽释放在同一 timer 帧提交。宿主保留已消费的名称代次。
        occupancy.clear();
      }
    }

    @Override
    public void onWatermark(WatermarkEvent watermark, OutputCollector output) {
      if (!watermark.terminal()) return;
      if (slots != null) throw new IllegalStateException("PERIOD_CONTINUOUS_TERMINAL_UNSUPPORTED");
      long end = watermark.analysisEnd().instant().toEpochMilli();
      long start = windowStart(Math.subtractExact(end, 1));
      if (Math.addExact(start, MINUTE_MILLIS) != end
          && finish(start, end, watermark.publicationTime(), true, output)) {
        // 尾窗在 H 收尾后关闭原 timer，不能在恢复时留下尚未解释的窗口责任。
        context.timers().cancel(timerName(start));
      }
    }

    private boolean finish(long start, long end, TimestampValue publication, boolean partial, OutputCollector output) {
      var state = windows.inNamespace(new Int64Value(start));
      var previous = state.read();
      if (!previous.present()) return false;

      var stats = Statistics.decode((ObjectValue) previous.value());
      var key = (TextValue) context.current().businessKey();
      var identity = String.join("\n", "temperature-window-v1", context.runScope().value(), context.nodeId().value(),
          key.value(), Long.toString(start), Long.toString(end));
      var windowId = PackageDigest.ofBytes(identity.getBytes(StandardCharsets.UTF_8)).value();
      Map<String, PublicValue> values = Map.of("count", new Int64Value(stats.count()), "sum", new DecimalValue(stats.sum()),
          "min", new DecimalValue(stats.min()), "max", new DecimalValue(stats.max()),
          "avg", new DecimalValue(stats.sum().divide(BigDecimal.valueOf(stats.count()), 2, RoundingMode.HALF_UP)),
          "start", timestamp(start), "end", timestamp(end), "nominalEnd", timestamp(Math.addExact(start, MINUTE_MILLIS)),
          "windowId", new TextValue(windowId));
      output.emit("out", new OutputRecord(PeriodAggregatePlanner.OUTPUT_KIND, key, publication, new ObjectValue(values),
          new Quality(Set.of(partial ? "PARTIAL_TIME_RANGE" : "GOOD"), null, List.of()), new RecordChange.Append()));
      state.clear();
      return true;
    }

    private long windowStart(long millis) {
      return Math.addExact(origin, Math.multiplyExact(Math.floorDiv(Math.subtractExact(millis, origin), MINUTE_MILLIS), MINUTE_MILLIS));
    }
  }

  private record TimerSlots(StateAccess.ValueState occupancyBySlot) {
    private static final String PREFIX = "minute-slot-";

    Identity reserve(long start) {
      for (int index = 0; index < MAX_OPEN_WINDOWS; index++) {
        var slot = occupancyBySlot.inNamespace(new Int64Value(index));
        if (!slot.read().present()) {
          slot.update(new Int64Value(start));
          return new Identity(PREFIX + index);
        }
      }
      // 已接管输入仍由宿主保管。耗尽时停在原责任，不能挤掉尚未结算的窗口。
      throw new IllegalStateException("PERIOD_OPEN_WINDOW_LIMIT");
    }

    StateAccess.ValueState occupancy(Identity name, long start) {
      if (!name.value().startsWith(PREFIX)) throw new IllegalStateException("PERIOD_TIMER_SLOT_MISMATCH");
      int index;
      try {
        index = Integer.parseInt(name.value().substring(PREFIX.length()));
      } catch (NumberFormatException invalid) {
        throw new IllegalStateException("PERIOD_TIMER_SLOT_MISMATCH", invalid);
      }
      if (index < 0 || index >= MAX_OPEN_WINDOWS) throw new IllegalStateException("PERIOD_TIMER_SLOT_MISMATCH");

      var slot = occupancyBySlot.inNamespace(new Int64Value(index));
      var bound = slot.read();
      if (!bound.present() || !(bound.value() instanceof Int64Value window) || window.value() != start) {
        throw new IllegalStateException("PERIOD_TIMER_SLOT_MISMATCH");
      }
      return slot;
    }
  }

  private record Statistics(long count, BigDecimal sum, BigDecimal min, BigDecimal max) {
    Statistics add(BigDecimal value) {
      return new Statistics(Math.incrementExact(count), sum.add(value), min.min(value), max.max(value));
    }

    ObjectValue encode() {
      return new ObjectValue(Map.of("count", new Int64Value(count), "sum", new DecimalValue(sum),
          "min", new DecimalValue(min), "max", new DecimalValue(max)));
    }

    static Statistics decode(ObjectValue state) {
      var fields = state.values();
      return new Statistics(((Int64Value) fields.get("count")).value(), ((DecimalValue) fields.get("sum")).value(),
          ((DecimalValue) fields.get("min")).value(), ((DecimalValue) fields.get("max")).value());
    }
  }

  private static Identity timerName(long start) { return new Identity("minute-" + start); }

  private static TimestampValue timestamp(long millis) {
    var time = Instant.ofEpochMilli(millis);
    return new TimestampValue(time.getEpochSecond(), time.getNano());
  }
}
