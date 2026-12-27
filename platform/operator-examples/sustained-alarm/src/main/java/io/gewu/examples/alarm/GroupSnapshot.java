package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import io.gewu.platform.contracts.PublicValue.*;

/** 机组完整性和均值由受信宿主按快照计算。无上游端口，不接受连接信息或客户端提供的均值。 */
public final class GroupSnapshot implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final EventContract READING = contract();

  private static EventContract contract() {
    var string = new EventContract.Field(ValueType.Primitive.STRING, true, null, null);
    var time = new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null);
    return new EventContract(new Identity("group-temperature-snapshot"), Set.of("group-temperature-snapshot"),
        Map.of("groupId", string, "effectiveTime", time, "membersVersion", string, "validUntil", time,
            "membersComplete", new EventContract.Field(ValueType.Primitive.BOOLEAN, true, null, null),
            "meanTemperature", new EventContract.Field(new ValueType.NullableType(
                new ValueType.DecimalType(24, 6)), true, "Cel", null)),
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("groupId"), true),
        Set.of("GOOD", "UNKNOWN"));
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    if (!config.value().values().isEmpty()) throw new IllegalArgumentException("CONNECTOR_CONFIG_FORBIDDEN");
    return new ValidationResult(List.of());
  }

  @Override public PortShape describePorts(ConfigView config) {
    validateConfig(config);
    var shape = new PortContract.EventRequirement(READING.recordKinds(), READING.changeSemantics().modes(),
        READING.timeSemantics().domain(), List.of(), READING.qualityCodes(), false);
    var out = new PortContract("out", PortContract.Direction.OUTPUT, "source",
        new PortContract.Cardinality(1, 1), shape, PortContract.OutputRule.RESOLVED, null);
    return new PortShape(List.of(out));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    if (!"gewu.industrial.group-temperature-snapshot".equals(binding.operatorType()) || !inputs.byPort().isEmpty()
        || !context.resources().isEmpty()) throw new IllegalArgumentException("GROUP_SOURCE_INVALID");

    var partition = new NodeRequirements.Partition(new Identity("groups"), READING.keySemantics());
    var time = new NodeRequirements.Time(READING.timeSemantics().domain(),
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false);
    var requirements = new NodeRequirements(partition, time, new Identity("ordered"),
        NodeRequirements.AsyncMode.NONE, READING.changeSemantics().modes(), new Identity("upsert"),
        new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", READING), List.of(), requirements,
        Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    if (!Map.of("out", READING).equals(node.outputContracts())) throw new IllegalArgumentException("READING_REQUIRED");
    return new Operator() {
      @Override public void open() {}
      @Override public void close() {}

      /** 宿主只可注入已按输出契约核验的采集事件。禁止将到达时间当作读数时间或延长有效期。 */
      @Override public void onEvent(InputEvent input, OutputCollector output) {
        var event = input.event();
        var fields = event.payload().values();
        if (!input.inputPortId().equals("connector") || !event.recordKind().equals("group-temperature-snapshot")
            || !(event.entityKey() instanceof TextValue key) || !key.equals(fields.get("groupId"))
            || !(event.change() instanceof RecordChange.Upsert upsert)
            || !key.value().equals(upsert.resultKey().value()) || !event.eventTime().equals(fields.get("effectiveTime"))
            || !fields.keySet().equals(READING.fields().keySet())
            || !(fields.get("validUntil") instanceof TimestampValue expiry)
            || !expiry.instant().isAfter(event.eventTime().instant())
            || !(fields.get("membersVersion") instanceof TextValue version)
            || !(fields.get("membersComplete") instanceof BooleanValue complete)
            || !event.quality().flags().equals(Set.of(complete.value() ? "GOOD" : "UNKNOWN")))
          throw new IllegalArgumentException("GROUP_SNAPSHOT_REQUIRED");

        new PackageDigest(version.value());
        var mean = fields.get("meanTemperature");
        if (complete.value() ? !(mean instanceof DecimalValue number)
            || number.value().precision() > 24 || number.value().scale() != 6 : mean != NullValue.INSTANCE)
          throw new IllegalArgumentException("GROUP_MEAN_INVALID");
        output.emit("out", event.value());
      }
    };
  }
}
