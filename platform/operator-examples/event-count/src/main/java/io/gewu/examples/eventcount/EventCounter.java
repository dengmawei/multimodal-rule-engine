package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.EVENT_TIME;
import static io.gewu.platform.contracts.PublicValue.NullValue.INSTANCE;

/** 按宿主的空间、运行、节点与冻结组隔离。所有跨回调数据均由宿主与接管位置、动作、输出一起提交。 */
public final class EventCounter implements Operator, TimerAwareV2 {
  private final CountSpec spec;
  private final List<StateDescriptor> states;
  private final OperatorContext context;
  private StateAccess.MapState events;
  private StateAccess.ValueState periods;

  EventCounter(CountSpec spec, List<StateDescriptor> states, OperatorContext context) {
    this.spec = spec;
    this.states = states;
    this.context = context;
  }

  @Override public void open() {
    events = context.state().map(states.get(0));
    periods = context.state().value(states.get(1));
  }

  @Override public void close() {
    events = null;
    periods = null;
  }

  private RuntimeWindow window(long time) {
    var window = context.managedTime().windowFor(time, spec.branch());
    if (window.policy() != RuntimeWindow.Policy.STRICT
        || Math.subtractExact(window.endMillis(), window.startMillis()) != spec.width()
        || Math.floorMod(window.startMillis(), spec.width()) != Math.floorMod(spec.anchor(), spec.width()))
      throw new IllegalArgumentException("EVENT_WINDOW_MISMATCH");
    return window;
  }

  private static TextValue text(ObjectValue row, String name) {
    if (row.values().get(name) instanceof TextValue t && !t.value().isBlank() && t.value().length() <= 128
        && t.value().chars().noneMatch(Character::isISOControl)) return t;
    throw new IllegalArgumentException("EVENT_FIELD_INVALID/" + name);
  }

  private static PublicValue optional(ObjectValue row, String name) {
    return row.values().get(name) == INSTANCE ? INSTANCE : text(row, name);
  }

  private static long number(ObjectValue value, String key) {
    return ((Int64Value) value.values().get(key)).value();
  }

  /** 不拼接可歧义分隔符，不使用短摘要。时间、动作和对象属于冲突依据，不能并入事件键。 */
  private static TextValue identity(ObjectValue row) {
    String producer = text(row, "producerId").value();
    String scope = text(row, "scopeId").value();
    return new TextValue(producer.length() + ":" + producer + scope.length() + ":" + scope
        + text(row, "eventId").value());
  }

  private ObjectValue fact(ObjectValue row, long at) {
    var conditions = new ArrayList<PublicValue>();
    for (var item : spec.items()) {
      var result = item.condition() == null ? new TextValue("TRUE") : text(row, item.condition());
      if (!Set.of("TRUE", "FALSE", "UNKNOWN").contains(result.value()))
        throw new IllegalArgumentException("EVENT_CONDITION_INVALID");
      conditions.add(result);
    }
    return new ObjectValue(Map.of("time", new Int64Value(at), "action", text(row, "transition"),
        "object", optional(row, "objectId"), "episode", optional(row, "episodeId"),
        "conditions", new ListValue(conditions)));
  }

  private static Identity closeSlot(long end) { return new Identity("final." + end); }
  private static Identity purgeSlot(long end) { return new Identity("purge." + end); }

  @Override public void onEvent(InputEvent input, OutputCollector output) {
    var event = input.event();
    var row = event.payload();
    if (!input.inputPortId().equals("in") || !event.recordKind().equals("business-event")
        || !(event.change() instanceof RecordChange.Append) || !EventCount.INPUT_QUALITY.containsAll(event.quality().flags())
        || !event.entityKey().equals(context.current().businessKey()) || !event.entityKey().equals(text(row, "groupId")))
      throw new IllegalArgumentException("EVENT_ROUTE_MISMATCH");
    var time = event.eventTime();
    if (!time.equals(row.values().get("effectiveTime")) || time.nanoAdjustment() % 1_000_000 != 0)
      throw new IllegalArgumentException("EVENT_TIME_MISMATCH");
    var progress = context.current().watermark();
    if (progress != null && time.instant().isBefore(progress.instant()))
      throw new IllegalArgumentException("EVENT_BEHIND_PROGRESS");

    long at = time.instant().toEpochMilli();
    var window = window(at);
    var period = periods.inNamespace(ManagedTime.namespace(window));
    var previous = period.read();
    var key = identity(row);
    var fact = fact(row, at);
    var found = events.get(key);
    var evidence = found.present() ? (ObjectValue) found.value() : null;
    boolean duplicate = found.present() && evidence.values().get("original").equals(fact);
    boolean conflict = found.present() && !duplicate;

    // 容量不足抛错，宿主须放弃整批候选，不推进原位置。不驱逐保障期内的旧身份。
    if (!found.present()) {
      events.put(key, new ObjectValue(Map.of("original", fact, "conflict", INSTANCE)));
      // 在接管本条时检查对象上限，避免拖到窗尾才发现已提交的输入无法精确结算。
      if (spec.items().stream().anyMatch(CountSpec.Item::distinct)) summarize(window, false);
    } else if (conflict) {
      if (evidence.values().get("conflict") == INSTANCE)
        events.put(key, new ObjectValue(Map.of("original", evidence.values().get("original"), "conflict", fact)));
      context.diagnose(new Diagnostic("EVENT_ID_CONFLICT", Diagnostic.Severity.WARNING, Diagnostic.Phase.CONTRACT,
          new Diagnostic.Location(null, "/eventId", null), "同一业务身份的关键内容不一致，保留首次贡献",
          key.value(), false, event.eventId()));
    }

    var old = previous.present() ? (ObjectValue) previous.value() : null;
    period.update(new ObjectValue(Map.of(
        "inputs", increment(old, "inputs", true),
        "duplicates", increment(old, "duplicates", duplicate),
        "conflicts", increment(old, "conflicts", conflict))));
    if (!previous.present())
      context.managedTime().register(closeSlot(window.endMillis()), EVENT_TIME, window.endMillis(),
          new Int64Value(window.startMillis()));
  }

  private static Int64Value increment(ObjectValue old, String name, boolean increase) {
    long value = old == null ? 0 : number(old, name);
    return new Int64Value(increase ? Math.incrementExact(value) : value);
  }

  private static ObjectValue original(StateAccess.Entry entry) {
    return (ObjectValue) ((ObjectValue) entry.value()).values().get("original");
  }

  /** 有界小集合直接从原事件计算，每项每窗独立判定。同一对象两次触发只在 DISTINCT 中合并。 */
  private Map<String, PublicValue> summarize(RuntimeWindow window, boolean conflict) {
    var facts = new ArrayList<ObjectValue>();
    for (var entry : events.read(0, spec.maxEvents())) {
      var fact = original(entry);
      if (!window.contains(number(fact, "time"))) continue;
      facts.add(fact);
      conflict |= ((ObjectValue) entry.value()).values().get("conflict") != INSTANCE;
    }

    var result = new TreeMap<String, PublicValue>();
    result.put("unique", new Int64Value(facts.size()));
    for (int i = 0; i < spec.items().size(); i++) {
      var item = spec.items().get(i);
      var objects = new HashSet<PublicValue>();
      long count = 0;
      String status = "COMPLETE";
      for (var fact : facts) {
        if (!item.actions().contains(text(fact, "action").value())) continue;
        var value = ((ListValue) fact.values().get("conditions")).values().get(i);
        String condition = ((TextValue) value).value();
        if (condition.equals("FALSE")) continue;
        if (condition.equals("UNKNOWN")) {
          status = "UNKNOWN_CONDITION";
          continue;
        }
        if (item.distinct()) {
          var object = fact.values().get("object");
          if (object == INSTANCE) {
            status = "MISSING_OBJECT";
            continue;
          }
          if (!objects.add(object)) continue;
          if (objects.size() > spec.maxObjects()) throw new IllegalStateException("EVENT_OBJECT_LIMIT");
        }
        count = Math.incrementExact(count);
      }
      if (conflict) status = "IDENTITY_CONFLICT";
      result.put(item.field(), count == 0 && !status.equals("COMPLETE") ? INSTANCE : new Int64Value(count));
      result.put(item.field() + "Status", new TextValue(status));
    }
    return result;
  }

  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
    var action = timer.action();
    var window = window(((Int64Value) timer.payload()).value());
    long end = window.endMillis();
    long purgeAt = Math.addExact(end, spec.retention());
    if (action.domain() != EVENT_TIME) throw new IllegalArgumentException("EVENT_CLOCK_MISMATCH");

    // 只有窗尾已结算、可信进度又越过保障期才释放该窗的身份，检查点保留期限独立归宿主管理。
    if (action.slot().equals(purgeSlot(end)) && action.dueMillis() == purgeAt) {
      for (var entry : events.read(0, spec.maxEvents()))
        if (window.contains(number(original(entry), "time"))) events.remove(entry.key());
      return;
    }
    if (!action.slot().equals(closeSlot(end)) || action.dueMillis() != end)
      throw new IllegalArgumentException("EVENT_TIMER_MISMATCH");

    var period = periods.inNamespace(ManagedTime.namespace(window));
    var counts = (ObjectValue) period.read().value();
    var values = summarize(window, number(counts, "conflicts") > 0);
    boolean partial = spec.items().stream()
        .anyMatch(item -> !values.get(item.field() + "Status").equals(new TextValue("COMPLETE")));
    values.putAll(counts.values());
    values.put("groupId", context.current().businessKey());
    values.put("runScope", new TextValue(context.runScope().value()));
    values.put("nodeId", new TextValue(context.nodeId().value()));
    values.put("branch", new TextValue(spec.branch().value()));
    values.put("startMillis", new Int64Value(window.startMillis()));
    values.put("endMillis", new Int64Value(end));
    values.put("revision", new Int64Value(1));
    values.put("phase", new TextValue("FINAL"));

    period.clear();
    context.managedTime().register(purgeSlot(end), EVENT_TIME, purgeAt, timer.payload());
    var stamp = new TimestampValue(Math.floorDiv(end, 1000), Math.floorMod(end, 1000) * 1_000_000);
    var quality = new Quality(Set.of(partial ? "UNKNOWN" : "DERIVED"), "exact-count", List.of());
    output.emit("out", new OutputRecord("event-count", context.current().businessKey(), stamp,
        new ObjectValue(values), quality, new RecordChange.Append()));
  }
}
