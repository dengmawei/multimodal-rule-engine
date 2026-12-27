package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.window.WindowSpec.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 按设备消费宿主 ORDERED 分支。一个键只打开一个固定窗，跨窗只保留仍有效的最后一条原报。 */
public final class WindowStatistics extends WindowPlan {
  private static final Identity CLOSE = new Identity("window-close");

  public WindowStatistics() { super(false); }

  @Override ValueType.ObjectType stateSchema(WindowSpec spec) {
    var row = shape(Map.of("id", STRING, "at", INT64, "until", INT64, "value", optional(NUMBER)));
    return shape(Map.of("start", INT64, "revision", INT64, "rows", new ValueType.ArrayType(row)));
  }

  @Override public Aggregate create(ResolvedNode node, OperatorContext context) {
    return new Aggregate(context, read(node.canonicalConfig(), false),
        context.state().value(node.stateDescriptors().get(0)));
  }

  private record Aggregate(OperatorContext context, WindowSpec spec, StateAccess.ValueState state)
      implements Operator, TimerAwareV2 {
    @Override public void open() {}
    @Override public void close() {}

    private void save(long start, long revision, List<PublicValue> rows) {
      state.update(new ObjectValue(Map.of("start", new Int64Value(start),
          "revision", new Int64Value(revision), "rows", new ListValue(rows))));
    }

    private void schedule(long start, long after) {
      context.managedTime().register(CLOSE, spec.domain(), spec.next(start, after), new Int64Value(start));
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      require(context.current().businessKey().equals(event.entityKey()) && event.change() instanceof RecordChange.Append
          && event.eventTime().nanoAdjustment() % 1_000_000 == 0, "WINDOW_READING_REQUIRED");
      long at = event.eventTime().instant().toEpochMilli();
      long until = spec.held() ? num(event.payload(), "validUntil") : at;
      var value = event.payload().values().get("value");
      boolean good = event.quality().flags().equals(Set.of("GOOD"));
      require(good ? value instanceof DecimalValue && (!spec.held() || until > at)
          : event.quality().flags().equals(Set.of("BAD")), "WINDOW_INVALID_READING");
      String sample = str(event.payload(), "sampleId");
      var row = new ObjectValue(Map.of("id", new TextValue(sample), "at", new Int64Value(at),
          "until", new Int64Value(until), "value", good ? value : NullValue.INSTANCE));

      var previous = state.read();
      var last = previous.present() ? (ObjectValue) previous.value() : null;
      long start = last == null ? Math.max(spec.first(), spec.floor(at)) : num(last, "start");
      // 重放原接管位置由宿主去重。已关闭的旧窗不能通过前值路径写入下一窗。
      if (at < start && (start != spec.first() || last != null && num(last, "revision") > 0)) return;
      // 第一完整窗前的已知前值可用于保持，不能把中途启动的残窗当作完整窗。
      require(at < Math.addExact(start, spec.width()), "WINDOW_CLOSE_REQUIRED");
      var rows = last == null ? new ArrayList<PublicValue>() : new ArrayList<>(list(last, "rows"));
      for (var raw : rows) {
        var old = (ObjectValue) raw;
        if (sample.equals(str(old, "id"))) {
          require(old.equals(row), "WINDOW_SAMPLE_CONFLICT");
          return;
        }
        require(at >= num(old, "at"), "WINDOW_ORDER_REQUIRED");
      }

      if (at < start) rows.clear();
      if (at >= start || spec.held() && good && until > start) rows.add(row);
      if (last == null) schedule(start, start);
      save(start, last == null ? 0 : num(last, "revision"), rows);
    }

    @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
      var saved = (ObjectValue) state.read().value();
      long start = num(saved, "start");
      long asOf = timer.action().dueMillis();
      long revision = Math.incrementExact(num(saved, "revision"));
      require(CLOSE.equals(timer.action().slot()) && timer.action().domain() == spec.domain()
          && new Int64Value(start).equals(timer.payload()) && asOf > start
          && asOf <= Math.addExact(start, spec.width()), "WINDOW_TIMER_MISMATCH");

      var rows = list(saved, "rows");
      var fields = calculate(spec, start, asOf, rows);
      emit(context, spec, start, asOf, revision, fields, "windowMember", output);

      // 宿主同批保存输出、游标与下一代动作。没有新读数也要交付已结无值的结束依据。
      if (asOf == start + spec.width()) {
        var tail = rows.isEmpty() ? null : (ObjectValue) rows.get(rows.size() - 1);
        boolean carry = spec.held() && tail != null && num(tail, "until") > asOf
            && tail.values().get("value") instanceof DecimalValue;
        save(asOf, 0, carry ? List.of(tail) : List.of());
        schedule(asOf, asOf);
      } else {
        save(start, revision, rows);
        schedule(start, asOf);
      }
    }
  }

  /** 以接替、失效、原截止和本次截面中最早者截断。覆盖门槛按原分子分母比较。 */
  static Map<String, PublicValue> calculate(WindowSpec spec, long start, long asOf, List<PublicValue> rows) {
    var segments = new ArrayList<PublicValue>();
    BigDecimal numerator = BigDecimal.ZERO.setScale(NUMBER.scale());
    BigDecimal min = null, max = null;
    long count = 0, denominator = 0;
    for (int i = 0; i < rows.size(); i++) {
      var row = (ObjectValue) rows.get(i);
      long at = num(row, "at");
      if (at >= asOf) break;
      if (!(row.values().get("value") instanceof DecimalValue number)) continue;
      if (at >= start) count++;
      long weight = 1;
      if (spec.held()) {
        long from = Math.max(at, start);
        long to = Math.min(num(row, "until"), asOf);
        if (i + 1 < rows.size()) to = Math.min(to, num((ObjectValue) rows.get(i + 1), "at"));
        if (to <= from) continue;
        weight = to - from;
        segments.add(new ObjectValue(Map.of("id", row.values().get("id"), "from", new Int64Value(from),
            "to", new Int64Value(to), "value", number)));
      } else if (at < start) continue;

      denominator += weight;
      var value = number.value();
      numerator = numerator.add(value.multiply(BigDecimal.valueOf(weight)));
      min = min == null ? value : min.min(value);
      max = max == null ? value : max.max(value);
    }

    long duration = asOf - start;
    boolean enough = spec.held() ? denominator > 0 && denominator * 100 >= duration * spec.coverage()
        : count >= spec.minimum();
    var fields = new TreeMap<String, PublicValue>();
    fields.put("count", new Int64Value(count));
    fields.put("min", decimal(enough ? min : null));
    fields.put("max", decimal(enough ? max : null));
    fields.put("numerator", decimal(numerator));
    fields.put("denominator", new Int64Value(denominator));
    fields.put("coveredMillis", spec.held() ? new Int64Value(denominator) : NullValue.INSTANCE);
    fields.put("requiredMillis", spec.held() ? new Int64Value(duration) : NullValue.INSTANCE);
    fields.put("segments", new ListValue(segments));
    fields.put("mean", enough ? mean(numerator, denominator) : NullValue.INSTANCE);
    fields.put("reason", new TextValue(enough ? "OK" : spec.held() ? "LOW_COVERAGE" : "LOW_COUNT"));
    return fields;
  }
}
