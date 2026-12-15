package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** S2 验收包的节点解析器。入口提供摄氏温度事件，计算节点声明设备分区与两项托管状态。 */
public final class DeviceStatisticsPlanner implements OperatorPlanner,PortDescriber {
  private static final ValueType DECIMAL=new ValueType.DecimalType(18,2);
  private static final EventContract.KeySemantics KEY=new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("device-key"));

  @Override public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  @Override public PortShape describePorts(ConfigView config) {
    var requirement=new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(),Set.of("ORIGINAL_VALID"),true);
    var ports = new ArrayList<PortContract>();

    // 演示使用同一个包构造入口、计算和出口三类节点；端口按当前节点配置展开。
    if (!role(config,"source")) ports.add(new PortContract("in",PortContract.Direction.INPUT,"measurement",
        new PortContract.Cardinality(1,1),requirement,PortContract.OutputRule.NONE,null));
    if (!role(config,"sink")) ports.add(new PortContract("out",PortContract.Direction.OUTPUT,"measurement",
        new PortContract.Cardinality(1,1),requirement,PortContract.OutputRule.RESOLVED,null));
    return new PortShape(ports);
  }

  @Override public ResolvedNode resolve(ResolveContext context,ConfigView config,InputContracts inputs) {
    boolean stats = role(config, "operator");
    boolean sink = role(config, "sink");

    // 输入来源声明原始温度，计算节点声明计数和最大值输出；捕获节点没有输出契约。
    var fields=stats ? Map.of("count",new EventContract.Field(ValueType.Primitive.INT64,true,null,null),
        "max",new EventContract.Field(DECIMAL,true,"Cel",null),
        "trigger",new EventContract.Field(ValueType.Primitive.STRING,true,null,null))
        : Map.of("value",new EventContract.Field(DECIMAL,true,"Cel",null));
    var event=new EventContract(new Identity(stats ? "device-statistics" : "temperature"),Set.of("measurement"),fields,KEY,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),Set.of("ORIGINAL_VALID"));
    var descriptors=stats ? List.of(descriptor(context.nodeId(),"count",ValueType.Primitive.INT64),
        descriptor(context.nodeId(),"max",DECIMAL)) : List.<StateDescriptor>of();
    var requirements=new NodeRequirements(stats ? new NodeRequirements.Partition(new Identity("devices"),KEY)
        : new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event-time"),true,false),
        new Identity(sink ? "unordered" : "ordered"),NodeRequirements.AsyncMode.NONE,Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"),new Identity("default"));
    var binding=context.binding();
    return new ResolvedNode(context.nodeId(),binding.operatorType(),binding.packageDigest(),config,binding.configFingerprint(),
        describePorts(config),sink ? Map.of() : Map.of("out",event),descriptors,requirements,Map.of(),
        Set.of("PORT_DISCOVERY_V1"),List.of());
  }

  private static StateDescriptor descriptor(Identity node,String name,ValueType schema) {
    return new StateDescriptor(node,name,StateDescriptor.Kind.VALUE,KEY,schema,null,null,new Identity("public-value-json"),
        new Revision("1"),StateDescriptor.CleanupPolicy.retained(),new StateDescriptor.ResourceLimit(64,1));
  }

  private static boolean role(ConfigView config,String role) {
    return new PublicValue.TextValue(role).equals(config.value().values().get("role"));
  }
}
