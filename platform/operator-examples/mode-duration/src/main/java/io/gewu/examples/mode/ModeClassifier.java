package io.gewu.examples.mode;

import static io.gewu.examples.mode.ModeContracts.required;
import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract.Mode;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.BooleanValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.NullValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 等待同刻修订封闭后裁决状态变化。样本与过期同刻时，优先采用新样本。 */
public final class ModeClassifier {
  private static final String AGENDA = "pending-snapshot-times";
  private static final String POINT = "pending-device-snapshot";
  private static final String CURRENT = "settled-device-mode";
  private static final Identity TIMER = new Identity("settle-mode-transition");
  private static final int MAX_PENDING = 128;
  private static final ValueType POINT_TYPE = new ValueType.ObjectType(Map.of(
      "revision", required(INT64), "mode", required(STRING)));
  private static final ValueType CURRENT_TYPE = new ValueType.ObjectType(Map.of(
      "mode", required(STRING), "revision", required(INT64),
      "expires", required(new ValueType.NullableType(INT64))));

  private ModeClassifier() {}

  public static final class Planner extends ModePlanner {
    public Planner() { super(ModeContracts.SNAPSHOT, ModeContracts.CHANGE, fields(), true); }

    private static Set<String> fields() {
      var fields = new HashSet<>(ModeSettings.CALENDAR_FIELDS);
      fields.add("validityMillis");
      return Set.copyOf(fields);
    }

    @Override List<StateDescriptor> states(Identity nodeId) {
      return List.of(state(nodeId, AGENDA, new ValueType.ArrayType(INT64), null, 4_096),
          state(nodeId, POINT, POINT_TYPE, INT64, 256), state(nodeId, CURRENT, CURRENT_TYPE, null, 256));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var settings = new ModeSettings(node.canonicalConfig());
      settings.calendar(context.resources());
      return new Classifier(node, context, settings.range(), settings.validity());
    }
  }

  private record Current(Mode mode, long revision, Long expires) {}

  private static final class Classifier extends ModeOperator.Managed implements TimerAware, WatermarkAware {
    private final ModeSettings.Range range;
    private final long validity;

    Classifier(ResolvedNode node, OperatorContext context, ModeSettings.Range range, long validity) {
      super(node, context);
      this.range = range;
      this.validity = validity;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      requireKey(event.entityKey());
      long at = millis(event.eventTime());
      if (at < range.start() || at >= range.end()) throw new IllegalArgumentException("MODE_SNAPSHOT_OUTSIDE_RANGE");
      long revision = Long.parseLong(((RecordChange.Upsert) event.change()).revision().value());
      var point = state(POINT).inNamespace(new Int64Value(at));
      var previous = (ObjectValue) read(point);
      if (previous != null && number(previous, "revision") >= revision) return;

      var agenda = agenda();
      agenda.add(at);
      if (agenda.size() > MAX_PENDING) throw new IllegalStateException("MODE_PENDING_SNAPSHOT_LIMIT");
      var pointMode = classify(event.payload(), event.quality().flags().equals(Set.of("GOOD")));
      point.update(new ObjectValue(Map.of("revision", new Int64Value(revision), "mode", new TextValue(pointMode.name()))));
      saveAgenda(agenda);
      schedule(agenda, current());
    }

    @Override public void onTimer(TimerEvent timer, OutputCollector output) {
      long at = ((Int64Value) timer.payload()).value();
      var agenda = agenda();
      var before = current();
      if (!TIMER.equals(timer.timerName()) || !Long.valueOf(at).equals(next(agenda, before))
          || millis(timer.dueTime()) != Math.incrementExact(at)) {
        throw new IllegalStateException("MODE_SETTLEMENT_TIMER_MISMATCH");
      }

      var selected = Mode.UNKNOWN;
      Long expiry = null;
      if (agenda.remove(at)) {
        var point = state(POINT).inNamespace(new Int64Value(at));
        selected = Mode.valueOf(text((ObjectValue) read(point), "mode"));
        point.clear();
        saveAgenda(agenda);
        // 超过 H 的有效期限与本次有限运行无关，不注册越界定时器。
        if (selected != Mode.UNKNOWN && validity < range.end() - at) expiry = at + validity;
      }
      long revision = before.revision();
      if (selected != before.mode()) {
        revision = Math.incrementExact(revision);
        var device = device();
        output.emit("out", record("modeChange", device, at,
            Map.of("effectiveTime", timestamp(at), "mode", new TextValue(selected.name())),
            selected == Mode.UNKNOWN ? "UNKNOWN" : "GOOD", new RecordChange.Upsert(device, new Revision(Long.toString(revision)))));
      }

      var after = new Current(selected, revision, expiry);
      state(CURRENT).update(new ObjectValue(Map.of("mode", new TextValue(selected.name()), "revision", new Int64Value(revision),
          "expires", expiry == null ? NullValue.INSTANCE : new Int64Value(expiry))));
      schedule(agenda, after);
    }

    @Override public void onWatermark(WatermarkEvent event, OutputCollector output) {
      if (event.terminal() && (millis(event.analysisEnd()) != range.end() || next(agenda(), current()) != null)) {
        throw new IllegalStateException("MODE_FINALIZE_WITH_PENDING_TRANSITIONS");
      }
    }

    private Current current() {
      var value = (ObjectValue) read(state(CURRENT));
      if (value == null) return new Current(Mode.UNKNOWN, 0, null);
      var expires = value.values().get("expires");
      return new Current(Mode.valueOf(text(value, "mode")), number(value, "revision"),
          expires instanceof Int64Value millis ? millis.value() : null);
    }

    private TreeSet<Long> agenda() {
      var times = new TreeSet<Long>();
      if (read(state(AGENDA)) instanceof ListValue stored) {
        stored.values().forEach(value -> times.add(((Int64Value) value).value()));
      }
      return times;
    }

    private void saveAgenda(TreeSet<Long> agenda) {
      if (agenda.isEmpty()) state(AGENDA).clear();
      else state(AGENDA).update(new ListValue(agenda.stream().map(at -> (PublicValue) new Int64Value(at)).toList()));
    }

    private static Long next(TreeSet<Long> agenda, Current current) {
      if (agenda.isEmpty()) return current.expires();
      return current.expires() == null || agenda.first() <= current.expires() ? agenda.first() : current.expires();
    }

    private void schedule(TreeSet<Long> agenda, Current current) {
      Long next = next(agenda, current);
      // 来源 W 仅封闭 t<W，等待 t 的后继毫秒再统一处理同刻更新和过期。
      if (next == null) context.timers().cancel(TIMER);
      else context.timers().register(TIMER, timestamp(Math.incrementExact(next)), new Int64Value(next));
    }
  }

  private static Mode classify(ObjectValue payload, boolean valid) {
    if (!valid || !(payload.values().get("fault") instanceof BooleanValue fault)
        || !(payload.values().get("motorOn") instanceof BooleanValue motor)) return Mode.UNKNOWN;
    if (fault.value()) return Mode.FAULT;
    return motor.value() ? Mode.RUNNING : Mode.IDLE;
  }
}
