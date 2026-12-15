package io.gewu.examples.metershift;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.IntervalCoverageContract.*;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static io.gewu.examples.metershift.MeterContracts.required;
import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 同时间组经水位线封闭后只结算一对基线。区间输出、覆盖输出及状态一并交由宿主提交。 */
public final class CounterDelta {
  private static final String AGENDA = "unsettled-measurement-times";
  private static final String READING = "pending-meter-reading";
  private static final String BASELINE = "settled-meter-baseline";
  private static final Identity SETTLE = new Identity("settle-meter-reading");
  private static final int MAX_PENDING_TIMES = 128;
  private static final ValueType.ObjectType READING_TYPE = new ValueType.ObjectType(Map.of(
      "at", required(INT64), "value", required(new ValueType.NullableType(MeterContracts.READING)),
      "generation", required(STRING), "rollovers", required(new ValueType.NullableType(INT32)),
      "invalidReason", required(new ValueType.NullableType(STRING))));

  private CounterDelta() {}

  public static final class Planner extends MeterPlanner {
    public Planner() {
      super(MeterContracts.CHECKED, Map.of("out", IntervalCoverageContract.contract(), "error", MeterContracts.ERROR),
          union(MeterConfiguration.CALENDAR_SETTINGS, Set.of("modulus", "maxGapMillis")),
          union(STATE_CAPABILITIES, Set.of("EVENT_TIME_TIMER_V1", "BUSINESS_COVERAGE_V1")));
    }

    @Override void validate(MeterConfiguration settings) {
      settings.range();
      settings.modulus();
      settings.maxGap();
      settings.identity("calendarId");
      settings.identity("coverageDomain");
    }

    @Override List<StateDescriptor> states(Identity nodeId) {
      return List.of(managed(nodeId, AGENDA, new ValueType.ArrayType(INT64), null, 4_096),
          managed(nodeId, READING, READING_TYPE, INT64, 2_048), managed(nodeId, BASELINE, READING_TYPE, null, 2_048));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var settings = new MeterConfiguration(node.canonicalConfig());
      settings.calendar(context.resources());
      return new Counter(node, context, settings.range(), settings.identity("coverageDomain"),
          settings.modulus(), settings.maxGap());
    }
  }

  private static final class Counter extends MeterOperator.Managed implements TimerAware, WatermarkAware {
    private final MeterConfiguration.Range range;
    private final Identity domain;
    private final BigDecimal modulus;
    private final long maxGap;

    Counter(ResolvedNode node, OperatorContext context, MeterConfiguration.Range range, Identity domain,
        BigDecimal modulus, long maxGap) {
      super(node, context);
      this.range = range;
      this.domain = domain;
      this.modulus = modulus;
      this.maxGap = maxGap;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      requireKey(event.entityKey());
      long at = millis(event.eventTime());
      if (at < range.start() || at > range.end()) throw new IllegalArgumentException("METER_READING_OUTSIDE_RANGE");

      var value = amount(event.payload(), "value");
      var tag = event.payload().values().get("invalidReason");
      String invalid = tag instanceof TextValue reason ? reason.value() : null;
      String originalId = string(event.payload(), "sourceEventId");
      if (invalid == null && (value == null || value.signum() < 0 || value.compareTo(modulus) >= 0)) {
        invalid = "READING_OUTSIDE_MODULUS";
        output.emit("error", MeterRecords.error(event, originalId, invalid));
      }

      var wrap = event.payload().values().get("rollovers");
      var reading = new MeterCalculation.Reading(at, value, string(event.payload(), "generation"),
          wrap instanceof Int32Value count ? count.value() : null, invalid);
      var state = pending(at);
      var previous = parse((ObjectValue) read(state));
      if (previous != null) {
        if (previous.equals(reading) || "CONFLICTING_SAME_TIME_READING".equals(previous.invalidReason())) return;
        reading = new MeterCalculation.Reading(at, null, "", null, "CONFLICTING_SAME_TIME_READING");
        output.emit("error", MeterRecords.error(event, originalId, reading.invalidReason()));
      }

      var queue = agenda();
      queue.add(at);
      if (queue.size() > MAX_PENDING_TIMES) throw new IllegalStateException("METER_PENDING_MEASUREMENT_LIMIT");
      state.update(encode(reading));
      save(queue);
      arm(queue);
    }

    @Override public void onTimer(TimerEvent timer, OutputCollector output) {
      var queue = agenda();
      long at = ((Int64Value) timer.payload()).value();
      if (queue.isEmpty() || at != queue.first() || at == range.end() || !SETTLE.equals(timer.timerName())
          || millis(timer.dueTime()) != Math.incrementExact(at)) {
        throw new IllegalStateException("METER_SETTLEMENT_TIMER_MISMATCH");
      }

      var publication = context.current().targetWatermark();
      if (publication == null || millis(publication) <= at) {
        throw new IllegalStateException("METER_SETTLEMENT_TARGET_REQUIRED");
      }
      settle(at, publication, output);
      queue.remove(at);
      settleSealedEndpoint(queue, publication, output);
      save(queue);
      arm(queue);
    }

    @Override public void onWatermark(WatermarkEvent event, OutputCollector output) {
      if (!event.terminal()) {
        var queue = agenda();
        if (settleSealedEndpoint(queue, event.watermark(), output)) save(queue);
        return;
      }
      if (millis(event.analysisEnd()) != range.end()) throw new IllegalStateException("METER_ANALYSIS_HORIZON_MISMATCH");

      var queue = agenda();
      if (!queue.isEmpty()) {
        if (queue.size() != 1 || queue.first() != range.end()) throw new IllegalStateException("METER_SETTLEMENT_TIMERS_PENDING");
        // H 可作为右端读数。终结前不会为该时间点排入需要 H+1 的定时器。
        settle(range.end(), event.publicationTime(), output);
        queue.clear();
        save(queue);
      }

      var previous = parse((ObjectValue) read(state(BASELINE)));
      long cursor = previous == null ? range.start() : previous.at();
      if (cursor < range.end()) {
        emit(cursor, range.end(), event.publicationTime(), MeterCalculation.Delta.unknown("MISSING_END_READING"), output);
      }
    }

    private boolean settleSealedEndpoint(TreeSet<Long> queue, TimestampValue publication, OutputCollector output) {
      // 普通 W 只封闭 t<W。有右端读数时，W 越过 H 后可处理右端，无需等待 END。
      if (queue.size() != 1 || queue.first() != range.end() || millis(publication) <= range.end()) return false;
      settle(range.end(), publication, output);
      queue.clear();
      return true;
    }

    private void settle(long at, TimestampValue publication, OutputCollector output) {
      var pending = pending(at);
      var reading = parse((ObjectValue) read(pending));
      if (reading == null) throw new IllegalStateException("METER_PENDING_READING_MISSING");

      var baseline = state(BASELINE);
      var previous = parse((ObjectValue) read(baseline));
      if (previous == null && range.start() < at) {
        emit(range.start(), at, publication, MeterCalculation.Delta.unknown("MISSING_START_READING"), output);
      } else if (previous != null) {
        emit(previous.at(), at, publication, MeterCalculation.between(previous, reading, modulus, maxGap), output);
      }
      baseline.update(encode(reading));
      pending.clear();
    }

    private void emit(long from, long to, TimestampValue publication, MeterCalculation.Delta delta, OutputCollector output) {
      var address = new Address(device(), domain);
      var certainty = delta.quantity() == null ? Certainty.UNKNOWN : Certainty.KNOWN;
      var interval = new QuantityInterval(address, publication, intervalId(address, from, to), time(from), time(to),
          certainty, delta.quantity() == null ? null : delta.quantity().setScale(6), "kWh", delta.reason());
      output.emit("out", interval(interval));
      output.emit("out", boundary(new CoverageBoundary(address, publication, time(to))));
    }

    private StateAccess.ValueState pending(long at) {
      return state(READING).inNamespace(new Int64Value(at));
    }

    private TreeSet<Long> agenda() {
      var ordered = new TreeSet<Long>();
      if (read(state(AGENDA)) instanceof ListValue times) {
        times.values().forEach(value -> ordered.add(((Int64Value) value).value()));
      }
      return ordered;
    }

    private void save(TreeSet<Long> queue) {
      var state = state(AGENDA);
      if (queue.isEmpty()) {
        state.clear();
      } else {
        state.update(new ListValue(queue.stream().map(at -> (PublicValue) new Int64Value(at)).toList()));
      }
    }

    private void arm(TreeSet<Long> queue) {
      if (queue.isEmpty() || queue.first() == range.end()) {
        context.timers().cancel(SETTLE);
      } else {
        long at = queue.first();
        context.timers().register(SETTLE, time(Math.incrementExact(at)), new Int64Value(at));
      }
    }
  }

  private static MeterCalculation.Reading parse(ObjectValue stored) {
    if (stored == null) return null;
    var wraps = stored.values().get("rollovers");
    var reason = stored.values().get("invalidReason");
    return new MeterCalculation.Reading(number(stored, "at"), amount(stored, "value"), string(stored, "generation"),
        wraps instanceof Int32Value count ? count.value() : null, reason instanceof TextValue text ? text.value() : null);
  }

  private static ObjectValue encode(MeterCalculation.Reading reading) {
    return object(Map.of("at", new Int64Value(reading.at()), "value", decimal(reading.value()),
        "generation", text(reading.generation()), "rollovers",
        reading.rollovers() == null ? NullValue.INSTANCE : new Int32Value(reading.rollovers()),
        "invalidReason", reading.invalidReason() == null ? NullValue.INSTANCE : text(reading.invalidReason())));
  }
}
