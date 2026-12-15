package io.gewu.examples.groupalarm;

import io.gewu.examples.groupalarm.TemperatureRecords.Outcome;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.BooleanValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static io.gewu.examples.groupalarm.TemperatureContracts.optional;
import static io.gewu.examples.groupalarm.TemperatureContracts.required;
import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

/** 沿完整条件时间线追加告警事件；UNKNOWN 中断候选，保留已经活动的同一 episode。 */
public final class AlarmLifecycle {
  private static final String CURSOR = "condition-cursor";
  private static final String STATUS = "alarm-status";
  private static final ValueType.ObjectType CURSOR_TYPE =
      new ValueType.ObjectType(Map.of("revision", required(INT64), "at", required(INT64)));
  private static final ValueType.ObjectType STATUS_TYPE =
      new ValueType.ObjectType(Map.of("candidate", optional(INT64), "episode", optional(INT64)));

  private AlarmLifecycle() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.CONDITION, Map.of("out", TemperatureContracts.ALARM), TemperatureContracts.GROUP,
          false, Map.of(TemperatureConfig.SUSTAINED,
              config -> TemperatureConfig.durationMillis(config, TemperatureConfig.SUSTAINED, 60)));
    }

    @Override List<StateDescriptor> states(ResolveContext context) {
      var states = new ArrayList<>(TimelineOperator.pointStates(context.nodeId(), STRING));
      states.add(TimelineOperator.state(context.nodeId(), CURSOR, CURSOR_TYPE, null, 256));
      states.add(TimelineOperator.state(context.nodeId(), STATUS, STATUS_TYPE, null, 256));
      return states;
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new Lifecycle(node, context,
          TemperatureConfig.durationMillis(node.canonicalConfig(), TemperatureConfig.SUSTAINED, 60));
    }
  }

  private static final class Lifecycle extends TimelineOperator {
    private final long sustainedMillis;

    Lifecycle(ResolvedNode node, OperatorContext context, long sustainedMillis) {
      super(node, context);
      this.sustainedMillis = sustainedMillis;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      long at = acceptedTime(input);
      String group = groupId();
      if (!(event.change() instanceof RecordChange.Upsert change) || !group.equals(change.resultKey().value())
          || !group.equals(TemperatureRecords.text(event.payload(), "groupId"))
          || !event.eventTime().equals((TimestampValue) event.payload().values().get("effectiveTime"))) {
        throw new IllegalArgumentException("TEMPERATURE_CONDITION_IDENTITY_MISMATCH");
      }

      long revision = Long.parseLong(change.revision().value());
      var cursor = (ObjectValue) read(state(CURSOR));
      long expected = cursor == null ? 1 : Math.incrementExact(number(cursor, "revision"));
      if (revision != expected || !Long.toString(revision).equals(change.revision().value())
          || cursor != null && at <= number(cursor, "at")) {
        // 传输同身份重放由交换去重。到达这里的一条新变化必须对应唯一的下一修订和生效点。
        throw new IllegalArgumentException("TEMPERATURE_CONDITION_REVISION_GAP");
      }

      var condition = Outcome.valueOf(TemperatureRecords.text(event.payload(), "condition"));
      var complete = (BooleanValue) event.payload().values().get("membersComplete");
      if (complete.value() == (condition == Outcome.UNKNOWN)) {
        throw new IllegalArgumentException("TEMPERATURE_CONDITION_QUALITY_MISMATCH");
      }

      state(CURSOR).update(new ObjectValue(Map.of("revision", new Int64Value(revision), "at", new Int64Value(at))));
      enqueue(at, new TextValue(condition.name()));
    }

    @Override Long deadline() {
      Long candidate = status().candidate();
      return candidate == null ? null : Math.addExact(candidate, sustainedMillis);
    }

    @Override void settle(long at, PublicValue pending, OutputCollector output) {
      var status = status();
      Long candidate = status.candidate();
      Long episode = status.episode();
      if (candidate != null && Math.addExact(candidate, sustainedMillis) == at) {
        // 先结算刚结束的 TRUE 区间；恰满时长的同刻 FALSE 应在触发之后恢复。
        episode = at;
        candidate = null;
        emit(output, episode, at, "TRIGGERED");
      }

      if (pending instanceof TextValue text) {
        var outcome = Outcome.valueOf(text.value());
        switch (outcome) {
          case TRUE -> {
            if (candidate == null && episode == null) candidate = at;
          }
          case UNKNOWN -> candidate = null;
          case FALSE -> {
            candidate = null;
            if (episode != null) {
              emit(output, episode, at, "RECOVERED");
              episode = null;
            }
          }
        }
      }

      if (candidate == null && episode == null) {
        state(STATUS).clear();
      } else {
        var fields = new HashMap<String, PublicValue>();
        if (candidate != null) fields.put("candidate", new Int64Value(candidate));
        if (episode != null) fields.put("episode", new Int64Value(episode));
        state(STATUS).update(new ObjectValue(fields));
      }
    }

    private Status status() {
      var stored = (ObjectValue) read(state(STATUS));
      return stored == null ? new Status(null, null)
          : new Status(optionalNumber(stored, "candidate"), optionalNumber(stored, "episode"));
    }

    private void emit(OutputCollector output, long episodeTime, long at, String transition) {
      var group = new TextValue(groupId());
      // 规则节点、组及其触发时刻确定业务 episode。同 scope 传输效果仍由宿主帧及确认前沿管理。
      var episodeId = new TextValue("episode-" + digest(node.nodeId().value() + "|" + group.value() + "|" + episodeTime));
      var eventId = new TextValue("alarm-" + digest(episodeId.value() + "|" + transition + "|" + at));
      output.emit("out", TemperatureRecords.output(TemperatureContracts.ALARM, group, TemperatureRecords.time(at), Map.of(
          "groupId", group, "episodeId", episodeId, "eventId", eventId, "transition", new TextValue(transition),
          "effectiveTime", TemperatureRecords.time(at), "triggeredAt", TemperatureRecords.time(episodeTime)),
          TemperatureRecords.GOOD, new RecordChange.Append()));
    }

    private String groupId() {
      return ((TextValue) context.current().businessKey()).value();
    }
  }

  private static long number(ObjectValue object, String field) {
    return ((Int64Value) object.values().get(field)).value();
  }

  private static Long optionalNumber(ObjectValue object, String field) {
    return object.values().get(field) instanceof Int64Value value ? value.value() : null;
  }

  private static String digest(String identity) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(identity.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("TEMPERATURE_EVENT_ID_DIGEST_UNAVAILABLE", failure);
    }
  }

  private record Status(Long candidate, Long episode) {}
}
