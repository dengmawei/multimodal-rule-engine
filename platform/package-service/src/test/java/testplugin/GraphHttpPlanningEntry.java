package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 真实制品验收夹具。同一精确包按配置声明来源、转换和汇节点。 */
public class GraphHttpPlanningEntry implements OperatorPlanner, PortDescriber {
  private final NodeRequirements.AsyncMode asyncMode;
  private final EventContract.ChangeMode changes;
  private final boolean typedTemperature;

  public GraphHttpPlanningEntry() {
    this(NodeRequirements.AsyncMode.NONE,EventContract.ChangeMode.APPEND);
  }

  private GraphHttpPlanningEntry(NodeRequirements.AsyncMode asyncMode,EventContract.ChangeMode changes) {
    this(asyncMode,changes,false);
  }

  private GraphHttpPlanningEntry(NodeRequirements.AsyncMode asyncMode,EventContract.ChangeMode changes,boolean typedTemperature) {
    this.asyncMode=asyncMode;
    this.changes=changes;
    this.typedTemperature=typedTemperature;
  }

  public static final class StrictAsync extends GraphHttpPlanningEntry {
    public StrictAsync() { super(NodeRequirements.AsyncMode.STRICT,EventContract.ChangeMode.APPEND); }
  }

  public static final class Upsert extends GraphHttpPlanningEntry {
    public Upsert() { super(NodeRequirements.AsyncMode.NONE,EventContract.ChangeMode.UPSERT); }
  }

  public static final class TypedTemperature extends GraphHttpPlanningEntry {
    public TypedTemperature() { super(NodeRequirements.AsyncMode.NONE,EventContract.ChangeMode.APPEND,true); }
  }

  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  public PortShape describePorts(ConfigView config) {
    var fields = new ArrayList<PortContract.FieldRequirement>();
    fields.add(new PortContract.FieldRequirement("count",ValueType.Primitive.INT64,false));
    if (typedTemperature && role(config,"sink")) {
      var variant = config.value().values().get("inputVariant");
      var type = new PublicValue.TextValue("wrong-type").equals(variant) ? ValueType.Primitive.INT64 : new ValueType.DecimalType(18,2);
      var unit = new PublicValue.TextValue("wrong-unit").equals(variant) ? "K" : "Cel";
      fields.add(new PortContract.FieldRequirement("temperature",type,false,unit));
    }
    var requirement = new PortContract.EventRequirement(Set.of("measurement"), Set.of(changes),
        EventContract.TimeDomain.EVENT_TIME, fields, Set.of("ORIGINAL_VALID"), true);
    var ports = new ArrayList<PortContract>();
    if (!role(config,"source")) ports.add(new PortContract("in",PortContract.Direction.INPUT,"measurement",
        new PortContract.Cardinality(1,1),requirement,PortContract.OutputRule.NONE,null));
    if (!role(config,"sink")) ports.add(new PortContract("out",PortContract.Direction.OUTPUT,"measurement",
        new PortContract.Cardinality(1,1),requirement,PortContract.OutputRule.RESOLVED,null));
    return new PortShape(ports);
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    String node=context.nodeId().value();
    var kelvin=temperature("K");
    var celsius=temperature("Cel");
    var outputs = role(config,"sink") ? Map.<String, EventContract>of() : Map.of("out",role(config,"source") ? kelvin : celsius);
    if (!role(config,"source")) {
      var edge = inputs.byPort().get("in").get(0);
      String upstream = switch (node) {
        case "clean-a" -> "source";
        case "clean-b" -> "clean-a";
        case "sink" -> "clean-b";
        default -> throw new IllegalArgumentException("unexpected fixture node");
      };
      if (!edge.edgeId().value().equals("link-"+node) || !edge.upstreamNodeId().value().equals(upstream)
          || !edge.upstreamPortId().equals("out") || !edge.contract().equals(node.equals("clean-a") ? kelvin : celsius))
        throw new IllegalArgumentException("unexpected upstream proof");
    }
    var nodeAsync=role(config,"operator") ? asyncMode : NodeRequirements.AsyncMode.NONE;
    var outputChanges=role(config,"sink") && changes==EventContract.ChangeMode.UPSERT
        ? Set.<EventContract.ChangeMode>of() : Set.of(changes);
    var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event-time"),true,false),
        new Identity("ordered"),nodeAsync,outputChanges,
        new Identity(changes==EventContract.ChangeMode.UPSERT ? "upsert" : "append"),new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), outputs, List.of(), requirements, Map.of(),
        Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  private EventContract temperature(String unit) {
    // 更新流以必填 count 字段作为结果身份，使验收针对未开放的变化能力而非契约结构错误。
    var resultIdentity=changes==EventContract.ChangeMode.UPSERT ? List.of("count") : List.<String>of();
    return new EventContract(new Identity("temperature"), Set.of("measurement"),
        Map.of("count",new EventContract.Field(ValueType.Primitive.INT64,true,null,null),
            "temperature",new EventContract.Field(new ValueType.DecimalType(18,2),typedTemperature,unit,null)),
        new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1, Map.of()),
        new EventContract.ChangeSemantics(Set.of(changes),resultIdentity,true),
        Set.of("ORIGINAL_VALID"));
  }

  private static boolean role(ConfigView config,String role) {
    return new PublicValue.TextValue(role).equals(config.value().values().get("role"));
  }
}
