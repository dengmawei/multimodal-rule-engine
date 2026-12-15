package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 返回逻辑状态声明。schema 原始字节与包身份由宿主绑定。 */
public final class AsyncBindingPlanner implements OperatorPlanner, PortDescriber {
  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }
  public PortShape describePorts(ConfigView config) { return new PortShape(List.of()); }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var key = new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
    var state = new StateDescriptor(context.nodeId(), "cache", StateDescriptor.Kind.VALUE, key,
        ValueType.Primitive.STRING, null, null, new Identity("cache-codec"), new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(1024, 1));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("device"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("event-time"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.STRICT, Set.of(),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of(), List.of(state), requirements,
        Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
  }
}
