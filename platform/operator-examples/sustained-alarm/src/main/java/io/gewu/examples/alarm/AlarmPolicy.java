package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 一个节点维护一个定义。包可以随规则兼容升级，判断阈值等上游语义变化必须提升定义版本。 */
record AlarmPolicy(String kind, String definitionId, String definitionVersion, String ruleVersion,
                   RuntimeWindow.Policy policy, Evidence evidence, Members members,
                   String trigger, long triggerMillis, String recovery, long recoveryMillis) {
  enum Evidence { INTERVAL, POINT, FINAL_WINDOW }
  enum Members { STABLE, DYNAMIC, SINGLE }

  static AlarmPolicy read(ConfigView config) {
    var fields = config.value().values();
    var keys = Set.of("kind", "definitionId", "definitionVersion", "ruleVersion", "policy",
        "evidence", "members", "trigger", "triggerSeconds", "recovery", "recoverySeconds");
    for (var name : fields.keySet()) require(keys.contains(name), name, "未声明的配置项");

    var trigger = condition(fields, "trigger");
    var recovery = fields.containsKey("recovery") ? condition(fields, "recovery") : null;
    require(!trigger.equals(recovery), "recovery", "独立恢复必须与触发判断不同");
    var evidence = choice(fields, "evidence", Evidence.class);
    var members = fields.containsKey("members") ? choice(fields, "members", Members.class) : Members.STABLE;
    long on = millis(fields, "triggerSeconds");
    long off = millis(fields, "recoverySeconds");
    require(evidence == Evidence.INTERVAL || on == 0 && off == 0, "evidence", "离散点或终版窗口只支持两段零秒");

    return new AlarmPolicy(token(fields, "kind"), token(fields, "definitionId"),
        token(fields, "definitionVersion"), token(fields, "ruleVersion"),
        choice(fields, "policy", RuntimeWindow.Policy.class), evidence, members, trigger, on, recovery, off);
  }

  static final class Invalid extends IllegalArgumentException {
    final Diagnostic diagnostic;
    Invalid(String field, String reason) {
      super(reason);
      diagnostic = new Diagnostic("ALARM_INVALID", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
          new Diagnostic.Location(null, "/" + field, null), reason, null, false, null);
    }
  }

  static void require(boolean ok, String field, String message) {
    if (!ok) throw new Invalid(field, message);
  }

  private static String token(Map<String, PublicValue> fields, String name) {
    if (fields.get(name) instanceof TextValue s && s.value().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))
      return s.value();
    throw new Invalid(name, "需要有效标识");
  }

  private static String condition(Map<String, PublicValue> fields, String name) {
    String id = token(fields, name);
    require(id.matches("[A-Za-z][A-Za-z0-9_]{0,63}"), name, "需要具名条件标识");
    return id;
  }

  private static <E extends Enum<E>> E choice(Map<String, PublicValue> fields, String name, Class<E> type) {
    try { return Enum.valueOf(type, token(fields, name)); }
    catch (IllegalArgumentException e) { throw new Invalid(name, "不支持的模式"); }
  }

  private static long millis(Map<String, PublicValue> fields, String name) {
    if (fields.get(name) instanceof DecimalValue number && number.value().signum() >= 0) {
      try { return number.value().intValueExact() * 1000L; }
      catch (ArithmeticException e) { throw new Invalid(name, "秒数超界或非整数"); }
    }
    throw new Invalid(name, "需要非负整数秒");
  }

  RuntimeWindow.Domain domain() {
    return policy == RuntimeWindow.Policy.STRICT ? RuntimeWindow.Domain.EVENT_TIME : RuntimeWindow.Domain.RUNTIME_CLOCK;
  }

  String capability() {
    return new ManagedProfile(ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.valueOf(domain().name()),
        Set.of(ManagedProfile.Storage.VALUE)).capability();
  }

  String semantics() {
    return String.join("/", kind, definitionId, definitionVersion, policy.name(), evidence.name(), members.name(),
        trigger, Long.toString(triggerMillis), Objects.toString(recovery, ""), Long.toString(recoveryMillis));
  }
}
