package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.EVENT_TIME;

/** 每个业务键一条已解释前沿和有界的未封闭读数。定时、状态与输出均交由宿主随原批提交。 */
abstract class AdjacentMeasurements implements Operator, TimerAwareV2 {
  private static final Identity SEAL = new Identity("seal-measurement");
  private final OperatorContext context;
  private final EventContract input;
  private final String field;
  private final StateAccess.ValueState last;
  private final StateAccess.MapState pending;
  final long maxGap;

  AdjacentMeasurements(ResolvedNode node, OperatorContext context, boolean counter) {
    this.context = context;
    var config = node.canonicalConfig().value();
    field = string(config, "field");
    input = input(counter, string(config, "unit"));
    maxGap = ChangePlanner.gap(config);
    last = context.state().value(node.stateDescriptors().get(0));
    pending = context.state().map(node.stateDescriptors().get(1));
  }

  record Reading(ObjectValue data) {
    long at() { return ((Int64Value) data.values().get("at")).value(); }
    String id() { return string(data, "sampleId"); }
    String status() { return string(data, "status"); }
    boolean valid() { return "GOOD".equals(status()); }
    BigDecimal value() { return number("value"); }
    BigDecimal number(String key) {
      var value = data.values().get(key);
      return value == NullValue.INSTANCE ? null : exact(((DecimalValue) value).value());
    }
    String reference(String key) {
      return data.values().get(key) == NullValue.INSTANCE ? null : new Identity(string(data, key)).value();
    }
    Reading mark(String status) {
      var values = new HashMap<>(data.values());
      values.put("status", text(status));
      return new Reading(new ObjectValue(values));
    }
  }

  @Override public final void open() {}
  @Override public final void close() {}

  Reading check(PublicValue key, Reading reading) { return reading; }

  abstract Reading explain(PublicValue key, Reading left, Reading right, long publication, OutputCollector out);

  private Reading previous() {
    var value = last.read();
    return value.present() ? new Reading((ObjectValue) value.value()) : null;
  }

  // 固定宽度按字符串排序，翻转符号位使负时间也保持事件顺序。
  private static TextValue position(long at) {
    return text(HexFormat.of().toHexDigits(at ^ Long.MIN_VALUE));
  }

  private void schedule(long at) {
    context.managedTime().register(SEAL, EVENT_TIME, Math.incrementExact(at), new Int64Value(at));
  }

  @Override public final void onEvent(InputEvent item, OutputCollector out) {
    var event = item.event();
    if (!"in".equals(item.inputPortId()) || !event.entityKey().equals(context.current().businessKey())
        || !(event.change() instanceof RecordChange.Append) || !input.recordKinds().contains(event.recordKind())
        || !event.payload().values().keySet().equals(input.fields().keySet()))
      throw new IllegalArgumentException("MEASUREMENT_BINDING_MISMATCH");
    if (!field.equals(string(event.payload(), "field"))
        || !((BooleanValue) event.payload().values().get("measured")).value()) return;

    long at = millis(event.eventTime());
    var left = previous();
    var watermark = context.current().watermark();
    if ((left != null && at <= left.at()) || (watermark != null && at < millis(watermark))) {
      context.diagnose(new Diagnostic("SEALED_MEASUREMENT", Diagnostic.Severity.INFO,
          Diagnostic.Phase.CONTRACT, new Diagnostic.Location(null, "", null),
          "已封闭时刻的重投或迟到读数不改写区间。", event.eventId().value(), false, null));
      return;
    }

    var values = new HashMap<>(event.payload().values());
    String sampleId = new Identity(string(event.payload(), "sampleId")).value();
    // 重投须保留原始时刻。仍持有的同一实测身份不能被补齐行挪到另一个时刻。
    if (left != null && left.id().equals(sampleId)) throw new IllegalArgumentException("SAMPLE_TIME_CHANGED");
    for (var entry : pending.read(0, ChangePlanner.PENDING_LIMIT)) {
      var queued = new Reading((ObjectValue) entry.value());
      if (queued.at() != at && queued.id().equals(sampleId))
        throw new IllegalArgumentException("SAMPLE_TIME_CHANGED");
    }
    values.put("at", new Int64Value(at));
    boolean good = event.quality().flags().equals(Set.of("GOOD")) && values.get("value") != NullValue.INSTANCE;
    values.put("status", text(good ? "GOOD" : "BAD_SAMPLE"));
    var reading = check(event.entityKey(), new Reading(new ObjectValue(values)));
    var key = position(at);
    var existing = pending.get(key);
    if (existing.present()) {
      // 同刻只留一个裁决。冲突是吸收态，后来的重投不能把它还原成可计量读数。
      var original = new Reading((ObjectValue) existing.value());
      if (!original.equals(reading) && !"CONFLICT".equals(original.status()))
        pending.put(key, original.mark("CONFLICT").data());
      return;
    }

    pending.put(key, reading.data());
    if (pending.read(0, 1).get(0).key().equals(key)) schedule(at);
  }

  @Override public final void onTimerV2(TimerEventV2 timer, OutputCollector out) {
    // W == T 时同刻仍可追加。只消费 T+1 到期的最早一笔，保留宿主穿插其他动作的机会。
    long at = ((Int64Value) timer.payload()).value();
    var first = pending.read(0, 1).get(0);
    if (!SEAL.equals(timer.action().slot()) || !first.key().equals(position(at))
        || timer.action().dueMillis() != Math.incrementExact(at))
      throw new IllegalStateException("MEASUREMENT_TIMER_MISMATCH");

    var right = new Reading((ObjectValue) first.value());
    var left = previous();
    if (right.at() != at || left != null && at <= left.at())
      throw new IllegalStateException("MEASUREMENT_ORDER_MISMATCH");

    var next = explain(context.current().businessKey(), left, right, timer.action().dueMillis(), out);
    last.update(next.data());
    pending.remove(first.key());
    var rest = pending.read(0, 1);
    if (!rest.isEmpty()) schedule(new Reading((ObjectValue) rest.get(0).value()).at());
  }
}
