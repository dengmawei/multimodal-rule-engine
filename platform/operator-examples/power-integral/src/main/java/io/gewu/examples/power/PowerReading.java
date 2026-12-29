package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 瞬时功率来源只转交宿主按获准绑定还原的事件。采样身份、质量和实测标志一律原样保留。 */
public final class PowerReading implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final EventContract READING = PowerPlanner.input();

  @Override public ValidationResult validateConfig(ConfigView config) {
    if (!config.value().values().isEmpty()) throw new IllegalArgumentException("CONNECTOR_CONFIG_FORBIDDEN");
    return new ValidationResult(List.of());
  }

  @Override public PortShape describePorts(ConfigView config) {
    validateConfig(config);
    var shape = new PortContract.EventRequirement(READING.recordKinds(), READING.changeSemantics().modes(),
        READING.timeSemantics().domain(), List.of(), READING.qualityCodes(), false);
    return new PortShape(List.of(new PortContract("out", PortContract.Direction.OUTPUT, "source",
        new PortContract.Cardinality(1, 1), shape, PortContract.OutputRule.RESOLVED, null)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    if (!"gewu.industrial.power-reading".equals(binding.operatorType())
        || !inputs.byPort().isEmpty() || !context.resources().isEmpty())
      throw new IllegalArgumentException("POWER_SOURCE_INVALID");

    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), READING.keySemantics()),
        new NodeRequirements.Time(READING.timeSemantics().domain(), NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, READING.changeSemantics().modes(),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", READING), List.of(), requirements,
        Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    if (!Map.of("out", READING).equals(node.outputContracts())) throw new IllegalArgumentException("POWER_SOURCE_INVALID");
    return new Operator() {
      @Override public void open() {}
      @Override public void close() {}

      @Override public void onEvent(InputEvent input, OutputCollector output) {
        var event = input.event();
        var fields = event.payload().values();
        if (!input.inputPortId().equals("connector") || !event.recordKind().equals("instantReading")
            || !(event.entityKey() instanceof TextValue) || !(event.change() instanceof RecordChange.Append)
            || !fields.keySet().equals(READING.fields().keySet()) || !new TextValue("power").equals(fields.get("field"))
            || !(fields.get("measured") instanceof BooleanValue) || !(fields.get("sampleId") instanceof TextValue)
            || event.quality().flags().size() != 1 || !READING.qualityCodes().containsAll(event.quality().flags()))
          throw new IllegalArgumentException("INSTANT_POWER_REQUIRED");

        output.emit("out", event.value());
      }
    };
  }
}
