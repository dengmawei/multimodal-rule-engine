package scenario;

import io.gewu.examples.change.Measurements;
import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/**
 * 回环联验独用的输入、班次和关联端口。只证明计划边界，不提供正式计算。
 * 表计原始契约直接使用发布方 Measurements.input，差值、旧周期关联均加载原始 ZIP。
 */
public final class ScenarioPlanner implements OperatorPlanner, PortDescriber, OperatorFactory, Operator, TimerAwareV2 {
  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  private static String mode(ConfigView config) {
    return ((PublicValue.TextValue) config.field("mode").value()).value();
  }

  private static EventContract event(String mode) {
    if (mode.equals("counter")) return Measurements.input(true, "kWh");
    boolean legacy = mode.equals("legacy");
    var fields = new TreeMap<String, EventContract.Field>();
    if (legacy) {
      fields.put("sampleGroup", new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
      fields.put("inlet", new EventContract.Field(ValueType.Primitive.FLOAT64, true, "MPa", null));
    } else {
      fields.put("amount", new EventContract.Field(IntervalCoverageContract.QUANTITY_TYPE, true, "kWh", null));
    }
    return new EventContract(new Identity(mode), Set.of(legacy ? "INPUT" : "ROW"), fields,
        legacy ? new EventContract.KeySemantics("asset", List.of("entityKey"), new Identity("text"))
            : IntervalCoverageContract.contract().keySemantics(),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1000000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
        Set.of(legacy ? "ORIGINAL_VALID" : "DERIVED"));
  }

  private static PortContract port(boolean input, EventContract event) {
    var shape = new PortContract.EventRequirement(event.recordKinds(), event.changeSemantics().modes(),
        EventContract.TimeDomain.EVENT_TIME, List.of(), event.qualityCodes(), true);
    return new PortContract(input ? "in" : "out", input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        "reading", new PortContract.Cardinality(1, 1), shape,
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  public PortShape describePorts(ConfigView config) {
    var mode = mode(config);
    var ports = new ArrayList<PortContract>();
    if (mode.equals("shift")) ports.add(port(true, IntervalCoverageContract.contract()));
    if (mode.equals("join")) ports.add(port(true, event("shift")));
    ports.add(port(false, event(mode)));
    return new PortShape(ports);
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var mode = mode(config);
    var output = event(mode);
    var key = output.keySemantics();
    var binding = context.binding();
    var demands = new NodeRequirements(new NodeRequirements.Partition(new Identity(mode.equals("legacy") ? "asset" : "devices"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, output.changeSemantics().modes(),
        new Identity("append"), new Identity("default"));
    var deps = new HashMap<Identity, PackageDigest>();
    context.resources().forEach((id, snapshot) -> deps.put(id, snapshot.contentDigest()));
    var states = new ArrayList<StateDescriptor>();
    if (mode.equals("shift") || mode.equals("join"))
      states.add(new StateDescriptor(context.nodeId(), "sum", StateDescriptor.Kind.VALUE, key,
          IntervalCoverageContract.QUANTITY_TYPE, null, ManagedTime.WINDOW_NAMESPACE, new Identity("public-value-json"),
          new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(64, 1)));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", output), states, demands, deps,
        Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME"
            + (states.isEmpty() ? "" : ".WINDOW")), List.of());
  }

  public ScenarioPlanner create(ResolvedNode node, OperatorContext context) { return new ScenarioPlanner(); }
  public void open() {}
  public void onEvent(InputEvent input, OutputCollector output) { throw new UnsupportedOperationException(); }
  public void onTimerV2(TimerEventV2 timer, OutputCollector output) { throw new UnsupportedOperationException(); }
  public void close() {}
}
