package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.*;

/** 可单独打包的 SDK 样例。算法只存在于样包中，宿主不识别泵、点位或公式。 */
@SamplingEntry(packageId = "pressure-sample", packageVersion = "1.0.0", operatorType = "sample.pressure")
public final class PressureSample implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final EventContract.KeySemantics KEY =
      new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("text"));
  private static final ValueType PRESSURE = new ValueType.DecimalType(8, 2);
  private static final ValueType MEMBERS = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
      "point", new ValueType.FieldSpec(ValueType.Primitive.STRING, true),
      "pressure", new ValueType.FieldSpec(PRESSURE, true))));
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  private static final Set<String> QUALITY = Set.of("ORIGINAL_VALID");

  public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  private static PortContract port(String id, SamplingPort.Structure kind, List<PortContract.FieldRequirement> fields) {
    boolean input = kind == SamplingPort.Structure.INPUT;
    var requirement = new PortContract.EventRequirement(Set.of(kind.name()), APPEND,
        EventContract.TimeDomain.EVENT_TIME, fields, QUALITY, false);
    return new PortContract(id, input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT, id,
        new PortContract.Cardinality(1, 1), requirement,
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(
        port("reading", SamplingPort.Structure.INPUT, List.of(
            new PortContract.FieldRequirement("point", ValueType.Primitive.STRING, false),
            new PortContract.FieldRequirement("pressure", PRESSURE, false, "MPa"))),
        port("difference", SamplingPort.Structure.ROW, List.of(
            new PortContract.FieldRequirement("delta", PRESSURE, false, "MPa"))),
        port("paired", SamplingPort.Structure.COLLECTION, List.of(
            new PortContract.FieldRequirement("members", MEMBERS, false)))));
  }

  public static EventContract contract(PortContract port) {
    var fields = new TreeMap<String, EventContract.Field>();
    for (var field : port.requirement().fields())
      fields.put(field.path(), new EventContract.Field(field.type(), true, field.unit(), null));
    return new EventContract(new Identity(port.portId()), port.requirement().acceptedKinds(), fields, KEY,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(APPEND, List.of(), false), QUALITY);
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    var ports = describePorts(config);
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("pump"), KEY),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("sampling"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, APPEND,
        new Identity("append"), new Identity("default"));
    var states = List.of(
        new StateDescriptor(context.nodeId(), "groups", StateDescriptor.Kind.VALUE, KEY,
            ValueType.Primitive.INT32, null, null, new Identity("public-value-json"), new Revision("1"),
            StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(16, 1)),
        new StateDescriptor(context.nodeId(), "latest", StateDescriptor.Kind.MAP, KEY,
            PRESSURE, ValueType.Primitive.STRING, null, new Identity("public-value-json"), new Revision("1"),
            StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(256, 2)));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), ports, Map.of("difference", contract(ports.require("difference")),
            "paired", contract(ports.require("paired"))), states, requirements, Map.of(),
        Set.of("PORT_DISCOVERY_V1", SAMPLING_GROUP_V1, "KEYED_STATE_V1", MANAGED_VALUE_STATE_V1,
            BOUNDED_MAP_STATE_V1), List.of());
  }

  public Pair create(ResolvedNode node, OperatorContext context) {
    return new Pair(context.state().value(node.stateDescriptors().get(0)),
        context.state().map(node.stateDescriptors().get(1)));
  }

  public record Pair(StateAccess.ValueState groups, StateAccess.MapState latest) implements SamplingGroupOperator {
    public void open() {}
    public void close() {}

    public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      var previous = groups.read();
      groups.update(new Int32Value(previous.present() ? ((Int32Value) previous.value()).value() + 1 : 1));
      for (var input : group.inputs()) {
        var payload = input.event().payload();
        latest.put(payload.field("point").value(), payload.field("pressure").value());
      }

      var inlet = latest.get(new TextValue("inlet"));
      var outlet = latest.get(new TextValue("outlet"));
      if (!inlet.present() || !outlet.present()) return;
      var delta = ((DecimalValue) outlet.value()).value().subtract(((DecimalValue) inlet.value()).value());
      var event = group.inputs().get(group.inputs().size() - 1).event();
      output.emit("difference", new OutputRecord("ROW", group.businessKey(), event.eventTime(),
          new ObjectValue(Map.of("delta", new DecimalValue(delta))), event.quality(), new RecordChange.Append()));
      var rows = new ArrayList<PublicValue>();
      for (var entry : latest.read(0, 2))
        rows.add(new ObjectValue(Map.of("point", entry.key(), "pressure", entry.value())));
      output.emit("paired", new OutputRecord("COLLECTION", group.businessKey(), event.eventTime(),
          new ObjectValue(Map.of("members", new ListValue(rows))), event.quality(), new RecordChange.Append()));
    }
  }
}
