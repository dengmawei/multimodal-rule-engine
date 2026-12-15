package io.gewu.examples.devicearea;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 样本入口和隔离捕获各有独立包和端口。读写动作由宿主连接器承担。 */
abstract class LookupEndpointPlanner implements OperatorPlanner, PortDescriber {
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  private final boolean source;

  LookupEndpointPlanner(boolean source) {
    this.source = source;
  }

  @Override
  public ValidationResult validateConfig(ConfigView config) {
    if (config.value().values().isEmpty()) return new ValidationResult(List.of());
    return new ValidationResult(List.of(new Diagnostic("LOOKUP_CONNECTOR_CONFIG_UNSUPPORTED",
        Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
        "此连接器使用当前运行的受控输入或捕获目标。",
        null, false, null)));
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    String kind = source ? "measurement" : DeviceAreaPlanner.OUTPUT;
    var requirement = new PortContract.EventRequirement(Set.of(kind), APPEND, EventContract.TimeDomain.EVENT_TIME,
        List.of(), source ? Set.of("GOOD") : Set.of("GOOD","UNKNOWN"), false, false);
    return new PortShape(List.of(new PortContract(source ? "out" : "in",
        source ? PortContract.Direction.OUTPUT : PortContract.Direction.INPUT, kind, new PortContract.Cardinality(1,1),
        requirement, source ? PortContract.OutputRule.RESOLVED : PortContract.OutputRule.NONE, null)));
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    if (!validateConfig(config).valid()) throw new IllegalArgumentException("LOOKUP_CONNECTOR_CONFIG_UNSUPPORTED");
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("event-time"), false, false),
        new Identity(source ? "ordered" : "unordered"), NodeRequirements.AsyncMode.NONE,
        APPEND, new Identity("append"), new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), source ? Map.of("out", measurement()) : Map.of(),
        List.of(), requirements, Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  private static EventContract measurement() {
    return new EventContract(new Identity("measurement"), Set.of("measurement"),
        Map.of("value", new EventContract.Field(new ValueType.DecimalType(18,2), true, "Cel", null)),
        new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(APPEND, List.of(), true), Set.of("GOOD"));
  }
}
