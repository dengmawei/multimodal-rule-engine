package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 实际 ZIP 规划用的受审夹具。端口名称来自 Schema 填入的配置。 */
public final class PreparedPlanningEntry implements OperatorPlanner, PortDescriber {
  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  public PortShape describePorts(ConfigView config) {
    String port = ((PublicValue.TextValue)config.value().values().get("port")).value();
    var contract = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(),Set.of("ORIGINAL_VALID"),true);
    return new PortShape(List.of(new PortContract(port,PortContract.Direction.OUTPUT,"measurement",
        new PortContract.Cardinality(1,1),contract,PortContract.OutputRule.RESOLVED,null)));
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var ports = describePorts(config);
    var contract = new EventContract(new Identity("temperature"),Set.of("measurement"),Map.of(),
        new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1L,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),
        Set.of("ORIGINAL_VALID"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event-time"),true,false),
        new Identity("ordered"),NodeRequirements.AsyncMode.NONE,Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"),new Identity("default"));
    return new ResolvedNode(context.nodeId(),binding.operatorType(),binding.packageDigest(),config,
        binding.configFingerprint(),ports,Map.of(ports.ports().get(0).portId(),contract),List.of(),
        requirements,Map.of(),Set.of("PORT_DISCOVERY_V1"),List.of());
  }
}
