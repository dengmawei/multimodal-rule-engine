package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 用真实工厂返回类型和配置驱动的受管声明复测包服务，不在规划进程中执行回调。 */
public final class ManagedWindow implements OperatorPlanner, PortDescriber, OperatorFactory, Operator, TimerAwareV2 {
  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  public PortShape describePorts(ConfigView config) {
    var requirement = new PortContract.EventRequirement(Set.of("ROW"), Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME, List.of(), Set.of("DERIVED"), true);
    return new PortShape(List.of(new PortContract("out", PortContract.Direction.OUTPUT, "measurement",
        new PortContract.Cardinality(1, 1), requirement, PortContract.OutputRule.RESOLVED, null)));
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var key = new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("text"));
    var demands = new NodeRequirements(new NodeRequirements.Partition(new Identity("device"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("event-ms"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"), new Identity("default"));
    var state = new StateDescriptor(context.nodeId(), "sum", StateDescriptor.Kind.VALUE, key,
        ValueType.Primitive.INT64, null, ManagedTime.WINDOW_NAMESPACE, new Identity("public-value-json"),
        new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(64, 1));
    var clock = ((PublicValue.TextValue) config.field("clock").value()).value();
    var output = new EventContract(new Identity("sum"), Set.of("ROW"), Map.of(), key,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1000000, Map.of()),
        new EventContract.ChangeSemantics(demands.outputChanges(), List.of(), true), Set.of("DERIVED"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", output), List.of(state), demands, Map.of(),
        Set.of("KEYED_STATE_V1", "MANAGED_CALLBACKS_V2.EVENT." + clock + ".WINDOW"), List.of());
  }

  public ManagedWindow create(ResolvedNode node, OperatorContext context) { return new ManagedWindow(); }
  public void open() {}
  public void onEvent(InputEvent input, OutputCollector output) {}
  public void onTimerV2(TimerEventV2 timer, OutputCollector output) {}
  public void close() {}
}
