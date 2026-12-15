package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;
import static io.gewu.examples.groupalarm.TemperatureContracts.required;

/** 保存机组每个固定成员最后一个有效值，并按同刻原子裁决产生完整快照。 */
public final class LatestAssociation {
  private static final String SNAPSHOT = "member-snapshot";
  private static final ValueType.ArrayType SAMPLES = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
      "deviceId", required(STRING), "sourceEventId", required(STRING),
      "sampleMillis", required(INT64), "temperature", required(TemperatureContracts.TEMPERATURE))));
  private static final ValueType.ObjectType SNAPSHOT_TYPE = new ValueType.ObjectType(Map.of(
      "at", required(INT64), "revision", required(INT64), "samples", required(SAMPLES)));

  private LatestAssociation() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.RELATED, Map.of("out", TemperatureContracts.ASSOCIATION), TemperatureContracts.GROUP,
          true, Map.of(TemperatureConfig.RELATION_ID, TemperatureConfig::relationId, TemperatureConfig.MAX_AGE,
              config -> TemperatureConfig.durationMillis(config, TemperatureConfig.MAX_AGE, 150)));
    }

    @Override List<StateDescriptor> states(ResolveContext context) {
      var states = new ArrayList<>(TimelineOperator.pointStates(context.nodeId(), SAMPLES));
      states.add(TimelineOperator.state(context.nodeId(), SNAPSHOT, SNAPSHOT_TYPE, null, 16_384));
      return states;
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var relation = FixedRelation.bound(node.canonicalConfig(), context.resources());
      if (!relation.dependencies().equals(node.fixedDependencies())) {
        throw new IllegalArgumentException("TEMPERATURE_RELATION_BINDING_CHANGED");
      }
      return new Association(node, context, relation,
          TemperatureConfig.durationMillis(node.canonicalConfig(), TemperatureConfig.MAX_AGE, 150));
    }
  }

  private static final class Association extends TimelineOperator {
    private final FixedRelation relation;
    private final long maxAgeMillis;

    Association(ResolvedNode node, OperatorContext context, FixedRelation relation, long maxAgeMillis) {
      super(node, context);
      this.relation = relation;
      this.maxAgeMillis = maxAgeMillis;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      String groupId = groupId();
      String deviceId = TemperatureRecords.text(event.payload(), "deviceId");
      if (!groupId.equals(TemperatureRecords.text(event.payload(), "groupId"))
          || !groupId.equals(relation.groupByDevice().get(deviceId))) {
        throw new IllegalArgumentException("TEMPERATURE_SAMPLE_MEMBERSHIP_MISMATCH");
      }

      long at = acceptedTime(input);
      var value = (DecimalValue) event.payload().values().get("temperature");
      String sourceId = TemperatureRecords.text(event.payload(), "sourceEventId");
      var sample = new Sample(deviceId, sourceId, at, value);
      var pending = samples(read(point(at)));
      var previous = pending.get(deviceId);
      if (previous != null) {
        // 该来源未声明设备序号。同设备同刻以原始 eventId 字节序最后一条确定，不以到达顺序判新旧。
        int order = sourceId.compareTo(previous.sourceEventId());
        if (order == 0 && value.value().compareTo(previous.temperature().value()) != 0) {
          throw new IllegalArgumentException("TEMPERATURE_SAMPLE_ID_CONTENT_CONFLICT");
        }
        if (order <= 0) return;
      }
      pending.put(deviceId, sample);
      enqueue(at, encodeSamples(pending));
    }

    @Override void settle(long at, PublicValue pending, OutputCollector output) {
      var previous = snapshot();
      long revision = previous == null ? 1 : Math.incrementExact(number(previous, "revision"));
      var selected = samples(previous == null ? null : previous.values().get("samples"));
      // 先应用同刻替换，再依据新样本的有效期判断成员；避免同刻过期与刷新产生虚假 UNKNOWN。
      selected.putAll(samples(pending));
      state(SNAPSHOT).update(new ObjectValue(Map.of(
          "at", new Int64Value(at), "revision", new Int64Value(revision), "samples", encodeSamples(selected))));

      var group = relation.members().get(groupId());
      if (group == null) throw new IllegalStateException("TEMPERATURE_GROUP_NOT_BOUND");
      var members = new ArrayList<PublicValue>();
      BigDecimal sum = BigDecimal.ZERO;
      int valid = 0;
      for (String device : group.stream().sorted().toList()) {
        var sample = selected.get(device);
        boolean active = sample != null && expires(sample) > at;
        String status = active ? "GOOD" : sample == null ? "MISSING" : "EXPIRED";
        members.add(new ObjectValue(Map.of("deviceId", new TextValue(device), "status", new TextValue(status),
            "sampleTime", sample == null ? NullValue.INSTANCE : TemperatureRecords.time(sample.sampleMillis()),
            "temperature", active ? sample.temperature() : NullValue.INSTANCE)));
        if (active) {
          valid++;
          sum = sum.add(sample.temperature().value());
        }
      }

      boolean complete = valid == group.size();
      PublicValue mean = complete
          ? new DecimalValue(sum.divide(BigDecimal.valueOf(valid), TemperatureContracts.MEAN.scale(), RoundingMode.HALF_EVEN))
          : NullValue.INSTANCE;
      var groupKey = new TextValue(groupId());
      output.emit("out", TemperatureRecords.output(TemperatureContracts.ASSOCIATION, groupKey, TemperatureRecords.time(at),
          Map.of("groupId", groupKey, "effectiveTime", TemperatureRecords.time(at), "members", new ListValue(members),
              "membersComplete", new BooleanValue(complete), "meanTemperature", mean),
          complete ? TemperatureRecords.GOOD : Quality.unknown(), new RecordChange.Upsert(new Identity(groupKey.value()),
              new Revision(Long.toString(revision)))));
    }

    @Override Long deadline() {
      var snapshot = snapshot();
      if (snapshot == null) return null;
      long settled = number(snapshot, "at");
      return samples(snapshot.values().get("samples")).values().stream().map(this::expires)
          .filter(expiry -> expiry > settled).min(Long::compareTo).orElse(null);
    }

    private ObjectValue snapshot() {
      return (ObjectValue) read(state(SNAPSHOT));
    }

    private String groupId() {
      return ((TextValue) context.current().businessKey()).value();
    }

    private long expires(Sample sample) {
      return Math.addExact(sample.sampleMillis(), maxAgeMillis);
    }
  }

  private static long number(ObjectValue value, String field) {
    return ((Int64Value) value.values().get(field)).value();
  }

  private static TreeMap<String, Sample> samples(PublicValue value) {
    var samples = new TreeMap<String, Sample>();
    if (value instanceof ListValue list) {
      for (var item : list.values()) {
        var fields = (ObjectValue) item;
        String device = TemperatureRecords.text(fields, "deviceId");
        samples.put(device, new Sample(device, TemperatureRecords.text(fields, "sourceEventId"),
            number(fields, "sampleMillis"), (DecimalValue) fields.values().get("temperature")));
      }
    }
    return samples;
  }

  private static ListValue encodeSamples(Map<String, Sample> samples) {
    return new ListValue(samples.values().stream().map(sample -> (PublicValue) new ObjectValue(Map.of(
        "deviceId", new TextValue(sample.deviceId()), "sourceEventId", new TextValue(sample.sourceEventId()),
        "sampleMillis", new Int64Value(sample.sampleMillis()), "temperature", sample.temperature()))).toList());
  }

  private record Sample(String deviceId, String sourceEventId, long sampleMillis, DecimalValue temperature) {}
}
