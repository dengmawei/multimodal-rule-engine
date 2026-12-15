package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 受控验收的连接器声明。实际接管和捕获由平台对应的 Source 和 Sink 实现。 */
public final class PointTemperatureEndpointPlanner implements OperatorPlanner, PortDescriber {
  private static final ValueType VALUE = new ValueType.DecimalType(18, 2);
  private static final EventContract.KeySemantics KEYS =
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));

  @Override
  public ValidationResult validateConfig(ConfigView config) {
    return new ValidationResult(List.of());
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    boolean source = source(config);
    var requirement = new PortContract.EventRequirement(Set.of(source ? "measurement" : "temperature-window"),
        Set.of(EventContract.ChangeMode.APPEND), EventContract.TimeDomain.EVENT_TIME, List.of(),
        source ? Set.of("GOOD", "BAD") : Set.of("GOOD", "PARTIAL_TIME_RANGE"), false, false);
    return new PortShape(List.of(new PortContract(source ? "out" : "in",
        source ? PortContract.Direction.OUTPUT : PortContract.Direction.INPUT,
        source ? "temperature" : "statistics", new PortContract.Cardinality(1, 1), requirement,
        source ? PortContract.OutputRule.RESOLVED : PortContract.OutputRule.NONE, null)));
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var event = new EventContract(new Identity("point-temperature"), Set.of("measurement"),
        Map.of("value", new EventContract.Field(VALUE, true,
            config.value().values().containsKey("kelvin") ? "K" : "Cel", null)), KEYS,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("GOOD", "BAD"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null, null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity(source(config) ? "ordered" : "unordered"), NodeRequirements.AsyncMode.NONE,
        Set.of(EventContract.ChangeMode.APPEND), new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), source(config) ? Map.of("out", event) : Map.of(), List.of(), requirements, Map.of(),
        Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  private static boolean source(ConfigView config) {
    return new TextValue("source").equals(config.value().values().get("role"));
  }
}
