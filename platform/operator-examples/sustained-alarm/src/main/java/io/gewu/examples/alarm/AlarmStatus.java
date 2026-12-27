package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 一个回调内的工作副本。只保留当前开关、候选和最近依据，事件历史归宿主提交日志。 */
final class AlarmStatus {
  static final ValueType.ObjectType SCHEMA = schema();
  private final Map<String, PublicValue> fields = new TreeMap<>();

  private static ValueType.ObjectType schema() {
    var schema = new TreeMap<String, ValueType.FieldSpec>();
    for (var name : List.of("semantics", "definitionId", "ruleVersion", "definitionVersion", "phase",
        "reason", "evidenceId", "trigger", "recovery"))
      schema.put(name, new ValueType.FieldSpec(STRING, true));
    schema.put("active", new ValueType.FieldSpec(BOOLEAN, true));
    schema.put("evidenceTime", new ValueType.FieldSpec(TIMESTAMP, true));
    schema.put("processedThrough", new ValueType.FieldSpec(TIMESTAMP, true));
    for (var name : List.of("episodeId", "triggerEvidenceId", "membersVersion", "revision", "windowRevision"))
      schema.put(name, new ValueType.FieldSpec(STRING, false));
    for (var name : List.of("conditionSince", "boundarySince", "triggeredAt", "validUntil", "nextDue",
        "windowStart", "windowEnd"))
      schema.put(name, new ValueType.FieldSpec(TIMESTAMP, false));
    return new ValueType.ObjectType(schema);
  }

  AlarmStatus(FieldValue prior, AlarmPolicy spec) {
    if (prior.present()) {
      fields.putAll(((ObjectValue) prior.value()).values());
      // 兼容换版沿用原编号和动作。不兼容时不替旧版清状态或伪造恢复。
      if (!spec.semantics().equals(text("semantics")))
        throw new IllegalStateException(active() ? "ALARM_ACTIVE_VERSION_BLOCKED" : "ALARM_HANDOVER_REQUIRED");
    }
    set("semantics", spec.semantics());
    set("definitionId", spec.definitionId());
    set("definitionVersion", spec.definitionVersion());
    set("ruleVersion", spec.ruleVersion());
  }

  boolean active() { return fields.containsKey("episodeId"); }
  String text(String key) { return fields.get(key) instanceof TextValue t ? t.value() : null; }
  TimestampValue time(String key) { return (TimestampValue) fields.get(key); }
  void set(String key, String value) { put(key, value == null ? null : new TextValue(value)); }
  void put(String key, PublicValue value) {
    if (value == null) fields.remove(key);
    else fields.put(key, value);
  }

  ObjectValue snapshot() {
    fields.put("active", new BooleanValue(active()));
    boolean timing = time("conditionSince") != null;
    set("phase", active() ? (timing ? "RECOVERING" : "ACTIVE") : (timing ? "TRIGGERING" : "INACTIVE"));
    return new ObjectValue(fields);
  }
}
