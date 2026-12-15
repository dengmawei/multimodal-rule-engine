package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 旧 SPI 固定端口夹具。错误分支只改变时间精度，仍符合端口的通用约束。 */
public final class PackagedFixedPlanningEntry implements OperatorPlanner {
  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var requirement = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(),Set.of("ORIGINAL_VALID"),true);
    var shape = new PortShape(List.of(new PortContract("temperature-out",PortContract.Direction.OUTPUT,"measurement",
        new PortContract.Cardinality(1,1),requirement,PortContract.OutputRule.FIXED,null)));
    boolean drift = new PublicValue.BooleanValue(true).equals(config.value().values().get("drift"));
    var contract = new EventContract(new Identity("fixed-temperature"),
        Set.of("measurement"),Map.of(),new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",drift ? 2L : 1L,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),Set.of("ORIGINAL_VALID"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event-time"),true,false),
        new Identity("ordered"),NodeRequirements.AsyncMode.NONE,Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"),new Identity("default"));
    return new ResolvedNode(context.nodeId(),binding.operatorType(),binding.packageDigest(),config,
        binding.configFingerprint(),shape,Map.of("temperature-out",contract),List.of(),requirements,
        Map.of(),Set.of(),List.of());
  }
}
