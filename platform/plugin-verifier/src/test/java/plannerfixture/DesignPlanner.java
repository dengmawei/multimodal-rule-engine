package plannerfixture;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 两阶段规划的受审本地夹具，放入真正 JAR 后由子 JVM 加载。 */
public final class DesignPlanner implements OperatorPlanner, PortDescriber {
  @Override
  public ValidationResult validateConfig(ConfigView config) {
    if (mode(config).equals("slow")) {
      try { Thread.sleep(30_000); }
      catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
    return new ValidationResult(List.of());
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    if (!mode(config).equals("badoutput")) return shape("in");
    var original = shape("in");
    var out = original.require("out");
    return new PortShape(List.of(original.require("in"),
        new PortContract(out.portId(),out.direction(),out.role(),out.connections(),out.requirement(),
            PortContract.OutputRule.RESOLVED,null)));
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var event = inputs.byPort().get("in").get(0).contract();
    if (mode(config).equals("badoutput"))
      event = new EventContract(event.contractId(),Set.of("different-kind"),event.fields(),event.keySemantics(),
          event.timeSemantics(),event.changeSemantics(),event.qualityCodes());
    var dependencies = new HashMap<Identity,PackageDigest>();
    context.resources().forEach((id,resource) -> dependencies.put(id,resource.contentDigest()));
    var node = context.nodeId();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event-time"),true,false),
        new Identity("ordered"),NodeRequirements.AsyncMode.NONE,Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"),new Identity("default"));
    return new ResolvedNode(node,binding.operatorType(),binding.packageDigest(),config,binding.configFingerprint(),
        mode(config).equals("changed") ? shape("moved") : describePorts(config),Map.of("out",event),List.of(),
        requirements,dependencies,Set.of("PORT_DISCOVERY_V1"),List.of());
  }

  public static PortShape shape(String inputId) {
    var schema = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(new PortContract.FieldRequirement("value",new ValueType.DecimalType(20,4),false)),
        Set.of("ORIGINAL_VALID"),true);
    return new PortShape(List.of(
        new PortContract("out",PortContract.Direction.OUTPUT,"measurement",new PortContract.Cardinality(0,5),
            schema,PortContract.OutputRule.INHERIT,inputId),
        new PortContract(inputId,PortContract.Direction.INPUT,"measurement",new PortContract.Cardinality(1,1),
            schema,PortContract.OutputRule.NONE,null)));
  }

  private static String mode(ConfigView config) {
    return ((PublicValue.TextValue)config.value().values().get("mode")).value();
  }
}
