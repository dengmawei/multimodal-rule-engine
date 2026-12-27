package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** window 由上游一次冻结并传给关联端。起止确定一个对齐基准窗，观测起点决定首次可结算窗。 */
record WindowSpec(String field, String unit, Metric metric, RuntimeWindow.Policy policy,
                  long origin, long width, long observed, long refresh, long coverage, long minimum) {
  enum Metric { HELD, SAMPLES }

  static WindowSpec read(ConfigView view, boolean group) {
    var c = view.value();
    var fields = new HashSet<>(Set.of("field", "window", "policy", "observedFromMillis",
        "refreshMillis", "coveragePercent", "minimumSamples"));
    if (group) fields.addAll(Set.of("relation", "minimumMembers", "memberPercent"));
    var w = (ObjectValue) c.values().get("window");
    require(fields.containsAll(c.values().keySet()) && w != null
        && w.values().keySet().equals(Set.of("timeSource", "alignment", "startMillis", "endMillis", "metric", "unit"))
        && "FIXED".equals(str(w, "alignment")) && "SAMPLE".equals(str(w, "timeSource")), "WINDOW_CONFIG");
    // 计划准入协议对公共窗口边界使用十进制毫秒文本。
    long start = Long.parseLong(str(w, "startMillis"));
    var spec = new WindowSpec(new Identity(str(c, "field")).value(), str(w, "unit"),
        Metric.valueOf(str(w, "metric")), RuntimeWindow.Policy.valueOf(str(c, "policy")),
        start, Math.subtractExact(Long.parseLong(str(w, "endMillis")), start), num(c, "observedFromMillis"),
        option(c, "refreshMillis", 0), option(c, "coveragePercent", 100), option(c, "minimumSamples", 1));
    require(spec.unit.length() <= 32 && spec.width > 0 && spec.width <= 86_400_000
        && spec.refresh >= 0 && spec.refresh < spec.width
        && spec.coverage >= 0 && spec.coverage <= 100 && spec.minimum > 0
        && (spec.metric == Metric.HELD ? spec.minimum == 1 : spec.coverage == 100), "WINDOW_RANGE");
    Math.addExact(spec.first(), spec.width);
    return spec;
  }

  long floor(long at) {
    return Math.subtractExact(at, Math.floorMod(Math.subtractExact(at, origin), width));
  }

  long first() {
    return floor(observed) == observed ? observed : Math.addExact(floor(observed), width);
  }

  long next(long start, long after) {
    long end = Math.addExact(start, width);
    return refresh == 0 || end - after <= refresh ? end : after + refresh;
  }

  boolean held() { return metric == Metric.HELD; }

  /** 结果与连线共用版本化定义。单位带长度，避免分隔符改变字段边界。 */
  String definition() {
    return String.join("|", "fixed-v1", "SAMPLE", field, unit.length() + ":" + unit, metric.name(),
        policy.name(), Long.toString(origin), Long.toString(width), Long.toString(observed),
        Long.toString(refresh), Long.toString(coverage), Long.toString(minimum));
  }

  RuntimeWindow.Domain domain() {
    return policy == RuntimeWindow.Policy.STRICT ? RuntimeWindow.Domain.EVENT_TIME : RuntimeWindow.Domain.RUNTIME_CLOCK;
  }

  String capability() {
    return new ManagedProfile(ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.valueOf(domain().name()),
        Set.of(ManagedProfile.Storage.VALUE)).capability();
  }

  static void require(boolean ok, String reason) {
    if (!ok) throw new IllegalArgumentException(reason);
  }

  static String str(ObjectValue obj, String name) {
    if (obj.values().get(name) instanceof TextValue value && !value.value().isBlank()) return value.value();
    throw new IllegalArgumentException("WINDOW_TEXT_" + name);
  }

  static long option(ObjectValue obj, String name, long fallback) {
    return obj.values().containsKey(name) ? num(obj, name) : fallback;
  }

  static long num(ObjectValue obj, String name) {
    var value = obj.values().get(name);
    if (value instanceof DecimalValue d) return d.value().longValueExact();
    if (value instanceof Int64Value l) return l.value();
    if (value instanceof Int32Value i) return i.value();
    throw new IllegalArgumentException("WINDOW_NUMBER_" + name);
  }

  static List<PublicValue> list(ObjectValue value, String name) {
    return ((ListValue) value.values().get(name)).values();
  }
}
