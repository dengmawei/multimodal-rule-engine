package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 每泵测温入口。采集解析和原有效截止由获权连接器负责，图中无上游边，不接收连接参数。 */
public final class WindowReading implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final EventContract READING = WindowPlan.readings("℃", "temperature", true);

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
    if (!"gewu.industrial.window-reading".equals(binding.operatorType()) || !inputs.byPort().isEmpty()
        || !context.resources().isEmpty()) throw new IllegalArgumentException("WINDOW_SOURCE_INVALID");

    var partition = new NodeRequirements.Partition(new Identity("devices"), WindowPlan.DEVICE);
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
        if (!input.inputPortId().equals("connector") || !event.recordKind().equals("windowReading")
            || !(event.entityKey() instanceof PublicValue.TextValue)
            || !(event.payload().values().get("validUntil") instanceof PublicValue.Int64Value))
          throw new IllegalArgumentException("WINDOW_READING_REQUIRED");
        output.emit("out", event.value());
      }
    };
  }
}
