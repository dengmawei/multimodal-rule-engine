package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;

/** 同一节点共用冻结周期、分组和保障范围。计次与对象集合分别按项解释。 */
record CountSpec(Identity branch, long anchor, long width, int retention, int maxEvents, int maxObjects,
                 List<Item> items) {
  record Item(String field, Set<String> actions, boolean distinct, String condition) {}

  static final class Invalid extends IllegalArgumentException {
    final Diagnostic diagnostic;
    Invalid(String path, String reason) {
      super(reason);
      diagnostic = new Diagnostic("EVENT_COUNT_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
          new Diagnostic.Location(null, path, null), reason, null, false, null);
    }
  }

  static void require(boolean ok, String path, String reason) {
    if (!ok) throw new Invalid(path, reason);
  }

  private static void keys(ObjectValue row, String path, String... names) {
    require(Set.of(names).containsAll(row.values().keySet()), path, "存在未支持的配置");
  }

  private static String text(PublicValue value, String path) {
    if (value instanceof TextValue t && !t.value().isBlank() && t.value().length() <= 128
        && t.value().chars().noneMatch(Character::isISOControl)) return t.value();
    throw new Invalid(path, "需要非空短文本");
  }

  private static int limit(ObjectValue row, String field, int max) {
    if (row.values().get(field) instanceof DecimalValue n) {
      try {
        int value = n.value().intValueExact();
        if (value > 0 && value <= max) return value;
      } catch (ArithmeticException ignored) {
        // 统一按配置字段定位越界和非整数。
      }
    }
    throw new Invalid("/" + field, "需要 1 至 " + max + " 的整数");
  }

  private static List<PublicValue> list(PublicValue value, String path, int max) {
    if (value instanceof ListValue l && !l.values().isEmpty() && l.values().size() <= max) return l.values();
    throw new Invalid(path, "需要 1 至 " + max + " 项");
  }

  private static String name(PublicValue raw, String path) {
    var name = text(raw, path);
    require(name.matches("[A-Za-z][A-Za-z0-9_]{0,63}"), path, "字段标识无效");
    return name;
  }

  static CountSpec parse(ObjectValue row) {
    keys(row, "", "policy", "branch", "window", "retentionMillis", "maxEvents", "maxObjects", "items");
    var config = row.values();
    require(new TextValue("STRICT").equals(config.get("policy")), "/policy", "仅支持可信进度结算");
    var branch = text(config.get("branch"), "/branch");
    require(branch.matches("[A-Za-z0-9][A-Za-z0-9_.:-]*"), "/branch", "分支标识无效");
    if (!(config.get("window") instanceof ObjectValue window)) throw new Invalid("/window", "缺少冻结周期");
    keys(window, "/window", "timeSource", "alignment", "startMillis", "endMillis", "metric", "unit");
    Map.of("timeSource", "SAMPLE", "alignment", "FIXED", "metric", "events", "unit", "count")
        .forEach((key, expected) -> require(new TextValue(expected).equals(window.values().get(key)),
            "/window/" + key, "只支持按事件生效时间划分固定计数周期"));
    long anchor, width;
    try {
      anchor = Long.parseLong(text(window.values().get("startMillis"), "/window/startMillis"));
      width = Math.subtractExact(Long.parseLong(text(window.values().get("endMillis"), "/window/endMillis")), anchor);
    } catch (NumberFormatException | ArithmeticException e) {
      throw new Invalid("/window", "需要可表示的毫秒边界与跨度");
    }
    require(width > 0, "/window/endMillis", "终点须晚于起点");
    int retention = limit(row, "retentionMillis", Integer.MAX_VALUE);
    int events = limit(row, "maxEvents", 64);
    int objects = limit(row, "maxObjects", 64);
    require(anchor + width <= Long.MAX_VALUE - retention, "/retentionMillis", "首个清理边界超出毫秒范围");
    // 完整周期的清理动作也占用宿主槽位，不能在预览中承诺无限保留。
    require((retention - 1L) / width < 63, "/retentionMillis", "保留期超过受管定时容量");

    var items = new ArrayList<Item>();
    var fields = new HashSet<>(EventCount.baseFields().keySet());
    for (var raw : list(config.get("items"), "/items", 8)) {
      String path = "/items/" + items.size();
      if (!(raw instanceof ObjectValue item)) throw new Invalid(path, "需要计数项");
      keys(item, path, "field", "method", "actions", "condition");
      var values = item.values();
      String field = name(values.get("field"), path + "/field");
      require(fields.add(field) && fields.add(field + "Status"), path + "/field", "输出字段冲突");
      String method = text(values.get("method"), path + "/method");
      require(Set.of("COUNT", "DISTINCT").contains(method), path + "/method", "只支持次数或精确对象数");
      var actions = new HashSet<String>();
      for (var action : list(values.get("actions"), path + "/actions", 16))
        require(actions.add(text(action, path + "/actions")), path + "/actions", "重复动作");
      String condition = values.containsKey("condition")
          ? "condition_" + name(values.get("condition"), path + "/condition") : null;
      items.add(new Item(field, Set.copyOf(actions), method.equals("DISTINCT"), condition));
    }
    return new CountSpec(new Identity(branch), anchor, width, retention, events, objects, List.copyOf(items));
  }
}
