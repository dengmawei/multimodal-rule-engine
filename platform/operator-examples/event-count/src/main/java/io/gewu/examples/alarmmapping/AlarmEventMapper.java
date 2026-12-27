package io.gewu.examples.alarmmapping;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.alarmmapping.AlarmEventMapping.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 交接端校验真实所有者并写入来源标识。此处复核冻结边和本次运行，trace 本身不授予来源权限。 */
public final class AlarmEventMapper implements Operator, TimerAwareV2 {
  private final OperatorContext context;
  private final Map<String, PublicValue> config;
  private final Identity producer;

  AlarmEventMapper(OperatorContext context) {
    this.context = context;
    config = context.config().value().values();
    producer = new Identity(((TextValue) config.get("sourceNodeId")).value());
  }

  @Override public void open() {}
  @Override public void close() {}

  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
    throw new IllegalStateException("ALARM_MAPPING_TIMER_UNEXPECTED");
  }

  @Override public void onEvent(InputEvent input, OutputCollector output) {
    var event = input.event();
    if (!"in".equals(input.inputPortId()) || !"alarm-event".equals(event.recordKind())
        || !(event.change() instanceof RecordChange.Append)
        || !event.quality().flags().equals(ALARM.qualityCodes()))
      throw new IllegalArgumentException("ALARM_MAPPING_INPUT");
    if (!producer.equals(event.trace().get("sourceNodeId"))
        || !new Identity("out").equals(event.trace().get("sourcePortId")))
      throw new IllegalArgumentException("ALARM_MAPPING_SOURCE");

    var group = context.current().businessKey();
    var fields = event.payload().values();
    var scope = new TextValue(context.runScope().value());
    if (!scope.equals(fields.get("runScope")) || !GROUPS.equals(context.current().keyDomain())
        || !group.equals(event.entityKey())) throw new IllegalArgumentException("ALARM_MAPPING_SCOPE");
    for (var key : DEFINITION)
      if (!config.get(key).equals(fields.get(key))) throw new IllegalArgumentException("ALARM_MAPPING_DEFINITION/" + key);

    if (!fields.keySet().equals(ALARM.fields().keySet()))
      throw new IllegalArgumentException("ALARM_MAPPING_FIELDS");
    verifyEvidence(event, fields, (TextValue) group);

    // 机组事件没有泵级身份。保留原事件及依据，计次和缺失对象的独立可用性由下游判断。
    var mapped = new TreeMap<>(fields);
    mapped.put("producerId", config.get("sourceNodeId"));
    mapped.put("scopeId", scope);
    mapped.put("groupId", group);
    mapped.put("objectId", NullValue.INSTANCE);
    output.emit("out", new OutputRecord("business-event", group, event.eventTime(),
        new ObjectValue(mapped), event.quality(), event.change()));
  }

  private static String token(Map<String, PublicValue> fields, String name) {
    if (fields.get(name) instanceof TextValue text) return new Identity(text.value()).value();
    throw new IllegalArgumentException("ALARM_MAPPING_FIELD/" + name);
  }

  private static long time(Map<String, PublicValue> fields, String name) {
    if (fields.get(name) instanceof TimestampValue time && time.nanoAdjustment() % 1_000_000 == 0)
      return time.instant().toEpochMilli();
    throw new IllegalArgumentException("ALARM_MAPPING_TIME/" + name);
  }

  private static String digest(String... parts) {
    return PackageDigest.ofBytes(String.join("/", parts).getBytes(UTF_8)).value();
  }

  /** 按持续告警 1.0.0 的身份契约核对原编号。恢复引用已开启实例，不能拿恢复依据重建触发编号。 */
  private void verifyEvidence(EventRecord event, Map<String, PublicValue> fields, TextValue group) {
    String transition = token(fields, "transition");
    boolean opening = transition.equals("TRIGGERED");
    if (!opening && !transition.equals("RECOVERED")) throw new IllegalArgumentException("ALARM_MAPPING_TRANSITION");
    String evidence = token(fields, "evidenceId");
    if (!"alarm".equals(event.quality().method())
        || !event.quality().origins().equals(List.of(new Identity(evidence))))
      throw new IllegalArgumentException("ALARM_MAPPING_QUALITY");
    token(fields, "condition");
    long since = time(fields, "conditionSince");
    long evidenceTime = time(fields, "evidenceTime");
    long triggered = time(fields, "triggeredAt");
    long effective = time(fields, "effectiveTime");
    if (!event.eventTime().equals(fields.get("effectiveTime")) || since > evidenceTime || evidenceTime > effective
        || (opening ? triggered != effective : triggered > since))
      throw new IllegalArgumentException("ALARM_MAPPING_TIME");

    var episode = new PackageDigest(token(fields, "episodeId")).value();
    if (opening && !episode.equals(digest(context.runScope().value(), producer.value(), GROUPS.value(),
        group.value(), token(fields, "definitionId"), token(fields, "definitionVersion"),
        Long.toString(triggered), evidence)))
      throw new IllegalArgumentException("ALARM_MAPPING_EPISODE");
    if (!digest(episode, transition).equals(token(fields, "eventId")))
      throw new IllegalArgumentException("ALARM_MAPPING_EVENT");
  }
}
