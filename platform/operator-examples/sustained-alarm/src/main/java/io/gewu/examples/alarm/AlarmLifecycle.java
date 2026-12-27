package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.alarm.AlarmPolicy.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 每键只有一个边界动作。宿主负责同刻先结旧区间、按接管顺序交接新值并原子提交。 */
public final class AlarmLifecycle implements Operator, TimerAwareV2 {
  private static final Identity BOUNDARY = new Identity("alarmBoundary");
  private final OperatorContext context;
  private final AlarmPolicy spec;
  private final StateDescriptor descriptor;
  private StateAccess.ValueState state;

  AlarmLifecycle(OperatorContext context, AlarmPolicy spec, StateDescriptor descriptor) {
    this.context = context;
    this.spec = spec;
    this.descriptor = descriptor;
  }

  @Override public void open() { state = context.state().value(descriptor); }
  @Override public void close() { state = null; }

  @Override public void onEvent(InputEvent input, OutputCollector output) {
    var event = input.event();
    if (!event.entityKey().equals(context.current().businessKey()) || !event.recordKind().equals(spec.kind())
        || !(event.change() instanceof RecordChange.Append || event.change() instanceof RecordChange.Upsert))
      throw new IllegalArgumentException("ALARM_INPUT_MISMATCH");

    var status = new AlarmStatus(state.read(), spec);
    var at = event.eventTime();
    long now = millis(at);
    var fields = event.payload().values();
    if (event.eventId().value().equals(status.text("evidenceId"))) return;
    if (status.time("processedThrough") != null && now < millis(status.time("processedThrough"))) {
      diagnose("ALARM_LATE", "已结算的判断不接受历史改写", event);
      return;
    }
    if (event.change() instanceof RecordChange.Upsert update) {
      if (!new TextValue(update.resultKey().value()).equals(event.entityKey()))
        throw new IllegalArgumentException("ALARM_RESULT_KEY_MISMATCH");
      String previous = status.text("revision");
      if (previous != null && update.revision().compareTo(new Revision(previous)) <= 0) return;
      status.set("revision", update.revision().value());
    }
    if (spec.evidence() == Evidence.FINAL_WINDOW) {
      if (!(event.change() instanceof RecordChange.Append)) throw new IllegalArgumentException("ALARM_WINDOW_MUTABLE");
      if (!new BooleanValue(true).equals(fields.get("windowFinal"))) {
        diagnose("ALARM_WINDOW_NOT_FINAL", "过程版不参与正式告警", event);
        return;
      }
      if (!at.equals(fields.get("windowEnd")) || millis((TimestampValue) fields.get("windowStart")) >= now
          || at.equals(status.time("windowEnd"))) throw new IllegalArgumentException("ALARM_WINDOW_ORDER");
      for (var name : List.of("windowStart", "windowEnd", "windowRevision")) status.put(name, fields.get(name));
    }

    // 不能用新读数越过旧计时动作。上游重投不刷新有效期，已结算后迟到的变化交宿主处置。
    if (status.time("nextDue") != null && millis(status.time("nextDue")) <= now)
      throw new IllegalStateException("ALARM_BOUNDARY_PENDING");
    var since = status.time("conditionSince");
    if (at.equals(status.time("validUntil"))) since = status.time("boundarySince");
    status.put("boundarySince", null);
    status.set("evidenceId", event.eventId().value());
    status.put("evidenceTime", at);

    String trigger = outcome(fields, spec.trigger());
    String recovery = spec.recovery() == null ? switch (trigger) {
      case "TRUE" -> "FALSE";
      case "FALSE" -> "TRUE";
      default -> "UNKNOWN";
    } : outcome(fields, spec.recovery());
    String reason = "";
    if (spec.evidence() == Evidence.INTERVAL) {
      var until = fields.get("validUntil") instanceof TimestampValue end ? end : null;
      if (until == null || millis(until) <= now) {
        reason = until == null ? "MISSING_VALIDITY" : "EXPIRED";
        until = null;
      }
      status.put("validUntil", until);
      if (spec.members() == Members.STABLE) {
        String members = fields.get("membersVersion") instanceof TextValue value ? value.value() : null;
        if (members == null || members.isBlank()) reason = "MISSING_MEMBERS";
        if (since != null && !Objects.equals(status.text("membersVersion"), members)) {
          since = null;
          diagnose("ALARM_MEMBERS_CHANGED", "实际参与集合变化，重新验证连续区间", event);
        }
        status.set("membersVersion", members);
      }
      if (!reason.isEmpty()) trigger = recovery = "UNKNOWN";
    }

    status.set("trigger", trigger);
    status.set("recovery", recovery);
    boolean conflict = trigger.equals("TRUE") && recovery.equals("TRUE");
    String selected = status.active() ? recovery : trigger;
    if (conflict) {
      reason = "CONDITION_CONFLICT";
      diagnose("ALARM_CONFLICT", "触发和恢复同时成立，清除候选并保持原开关", event);
    } else if (selected.equals("UNKNOWN") && reason.isEmpty()) {
      String name = status.active() && spec.recovery() != null ? spec.recovery() : spec.trigger();
      reason = ((TextValue) fields.get("reason_" + name)).value();
    }

    status.set("reason", reason);
    status.put("conditionSince", null);
    if (!conflict && selected.equals("TRUE")) {
      status.put("conditionSince", since == null ? at : since);
      if (duration(status) == 0) transition(status, at, output);
    }
    save(status, at);
  }

  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
    // SDK 已核对原登记代次。只按业务到期时刻结算，不把唤醒时钟当作证据。
    var status = new AlarmStatus(state.read(), spec);
    var at = status.time("nextDue");
    if (at == null || !timer.action().slot().equals(BOUNDARY) || timer.action().domain() != spec.domain()
        || timer.action().dueMillis() != millis(at)) throw new IllegalStateException("ALARM_ACTION_MISMATCH");

    if (at.equals(deadline(status))) transition(status, at, output);
    if (at.equals(status.time("validUntil"))) {
      // 边界只保留一次接替机会。无接替时没有活动候选，也不能把缺测前后两段拼接。
      status.put("boundarySince", status.time("conditionSince"));
      status.put("conditionSince", null);
      status.set("trigger", "UNKNOWN");
      status.set("recovery", "UNKNOWN");
      status.set("reason", "EXPIRED");
    }
    save(status, at);
  }

  private long duration(AlarmStatus status) { return status.active() ? spec.recoveryMillis() : spec.triggerMillis(); }

  private TimestampValue deadline(AlarmStatus status) {
    var since = status.time("conditionSince");
    if (since == null) return null;
    long at = Math.addExact(millis(since), duration(status));
    return new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1_000_000);
  }

  private void save(AlarmStatus status, TimestampValue at) {
    var due = deadline(status);
    var end = status.time("validUntil");
    if (end != null && millis(end) > millis(at) && (due == null || millis(end) < millis(due)))
      due = end;
    if (due == null) context.managedTime().cancel(BOUNDARY, spec.domain());
    else context.managedTime().register(BOUNDARY, spec.domain(), millis(due), null);

    status.put("nextDue", due);
    status.put("processedThrough", at);
    state.update(status.snapshot());
  }

  private void transition(AlarmStatus status, TimestampValue at, OutputCollector output) {
    boolean closing = status.active();
    var key = (TextValue) context.current().businessKey();
    var run = context.runScope().value();
    var evidence = status.text("evidenceId");
    if (!closing) {
      // 身份只含稳定范围和开启依据。同一时刻的另一笔开启具有不同的来源事件身份。
      status.set("episodeId", digest(run, context.nodeId().value(), context.current().keyDomain().value(),
          key.value(), spec.definitionId(), spec.definitionVersion(), Long.toString(millis(at)), evidence));
      status.put("triggeredAt", at);
      status.set("triggerEvidenceId", evidence);
    }

    String episode = status.text("episodeId");
    String transition = closing ? "RECOVERED" : "TRIGGERED";
    var values = new TreeMap<String, PublicValue>();
    values.put("runScope", new TextValue(run));
    values.put("definitionId", new TextValue(spec.definitionId()));
    values.put("definitionVersion", new TextValue(spec.definitionVersion()));
    values.put("ruleVersion", new TextValue(spec.ruleVersion()));
    values.put("episodeId", new TextValue(episode));
    values.put("eventId", new TextValue(digest(episode, transition)));
    values.put("transition", new TextValue(transition));
    values.put("condition", new TextValue(closing && spec.recovery() != null ? spec.recovery() : spec.trigger()));
    values.put("conditionSince", status.time("conditionSince"));
    values.put("triggeredAt", status.time("triggeredAt"));
    values.put("effectiveTime", at);
    values.put("evidenceTime", status.time("evidenceTime"));
    values.put("evidenceId", new TextValue(evidence));
    values.put("policy", new TextValue(spec.policy().name()));
    if (spec.evidence() == Evidence.FINAL_WINDOW) {
      values.put("windowStart", status.time("windowStart"));
      values.put("windowEnd", status.time("windowEnd"));
      values.put("windowRevision", new TextValue(status.text("windowRevision")));
    }

    var quality = new Quality(Set.of("DERIVED"), "alarm", List.of(new Identity(evidence)));
    output.emit("out", new OutputRecord(SustainedAlarm.KIND, key, at, new ObjectValue(values),
        quality, new RecordChange.Append()));
    status.put("conditionSince", null);
    if (closing) {
      status.put("episodeId", null);
      status.put("triggeredAt", null);
      status.put("triggerEvidenceId", null);
    }
  }

  private static String digest(String... tokens) {
    return PackageDigest.ofBytes(String.join("/", tokens).getBytes(UTF_8)).value();
  }

  private static String outcome(Map<String, PublicValue> fields, String id) {
    var value = ((TextValue) fields.get("condition_" + id)).value();
    if (!Set.of("TRUE", "FALSE", "UNKNOWN").contains(value)) throw new IllegalArgumentException("ALARM_INVALID_RESULT");
    return value;
  }

  private static long millis(TimestampValue time) {
    if (time.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("ALARM_TIME_PRECISION");
    return time.instant().toEpochMilli();
  }

  private void diagnose(String code, String message, EventRecord event) {
    context.diagnose(new Diagnostic(code, Diagnostic.Severity.WARNING, Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null, "/in", null), message, null, false, event.eventId()));
  }
}
