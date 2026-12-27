package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 表底入口仅转交宿主按已冻结点码、源位置和同一原报重建的记录。缺失的换表凭据保持为空。 */
public final class CounterSource implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final EventContract READING = Measurements.input(true, "kWh");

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
    if (!"gewu.industrial.counter-source".equals(binding.operatorType()) || !inputs.byPort().isEmpty()
        || !context.resources().isEmpty()) throw new IllegalArgumentException("COUNTER_SOURCE_INVALID");

    var partition = new NodeRequirements.Partition(new Identity("devices"), READING.keySemantics());
    var time = new NodeRequirements.Time(READING.timeSemantics().domain(),
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false);
    var requirements = new NodeRequirements(partition, time, new Identity("ordered"),
        NodeRequirements.AsyncMode.NONE, READING.changeSemantics().modes(), new Identity("append"),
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

      @Override public void onEvent(InputEvent input, OutputCollector output) {
        var event = input.event();
        var fields = event.payload().values();
        if (!input.inputPortId().equals("connector") || !event.recordKind().equals("counterReading")
            || !(event.entityKey() instanceof PublicValue.TextValue)
            || !(event.change() instanceof RecordChange.Append)
            || !fields.keySet().equals(READING.fields().keySet())
            || !new PublicValue.TextValue("reading").equals(fields.get("field"))
            || !new PublicValue.BooleanValue(true).equals(fields.get("measured"))
            || !(fields.get("value") instanceof PublicValue.DecimalValue)
            || !(fields.get("sampleId") instanceof PublicValue.TextValue))
          throw new IllegalArgumentException("COUNTER_READING_REQUIRED");
        output.emit("out", event.value());
      }
    };
  }
}
