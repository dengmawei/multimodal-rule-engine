package io.gewu.examples.output;

import static io.gewu.examples.output.OutputMapping.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import java.util.function.Consumer;

/** 单边、单目标的终端包。按冻结字段投影，发布时钟、去重和交付均由宿主持有。 */
public final class ResultOutput implements OperatorPlanner, PortDescriber, OperatorFactory {
  private static final String TYPE = "gewu.result.publish";
  private static final Set<String> QUALITY = Set.of("GOOD", "ORIGINAL_VALID", "DERIVED", "CALCULATED", "VALID");
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      OutputMapping.read(config);
      return new ValidationResult(List.of());
    } catch (RuntimeException invalid) {
      String code = invalid.getMessage();
      if (code == null || !code.matches("(OUTPUT|POINT)_[A-Z_]+")) code = "OUTPUT_CONFIG_INVALID";
      String path = code.equals("POINT_EVERY_RESULT_REQUIRED") || code.equals("OUTPUT_PERIOD_CONFIG") ? "/publish"
          : code.equals("OUTPUT_COMPARE_FIELDS") ? "/compare" : "/fields";
      return new ValidationResult(List.of(new Diagnostic(code, Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, path, null),
          "请核对输出结构、字段映射与发布策略。", null, false, null)));
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var mapping = OutputMapping.read(config);
    var fields = mapping.fields().stream().map(field ->
        new PortContract.FieldRequirement(field.source(), field.type(), true, field.unit())).toList();
    var input = new PortContract.EventRequirement(Set.of(mapping.structure().name()), APPEND,
        EventContract.TimeDomain.EVENT_TIME, fields, QUALITY, false);
    return new PortShape(List.of(new PortContract("result", PortContract.Direction.INPUT, "result",
        new PortContract.Cardinality(1, 1), input, PortContract.OutputRule.NONE, null)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    require(binding != null && TYPE.equals(binding.operatorType())
        && context.availableCapabilities().contains("PORT_DISCOVERY_V1"), "OUTPUT_PACKAGE_MISMATCH");
    var mapping = OutputMapping.read(config);
    var destination = mapping.resource(context.resources());

    var edges = inputs.byPort().getOrDefault("result", List.of());
    require(inputs.byPort().size() == 1 && edges.size() == 1, "OUTPUT_SINGLE_EDGE_REQUIRED");
    var edge = edges.get(0);
    require(mapping.sourceNode().equals(edge.upstreamNodeId())
        && mapping.sourcePort().value().equals(edge.upstreamPortId()), "OUTPUT_SOURCE_MISMATCH");
    var input = edge.contract();
    require(input.recordKinds().equals(Set.of(mapping.structure().name()))
        && input.changeSemantics().modes().equals(APPEND)
        && input.timeSemantics().domain() == EventContract.TimeDomain.EVENT_TIME
        && QUALITY.containsAll(input.qualityCodes()), "OUTPUT_INPUT_MISMATCH");
    for (var column : mapping.fields()) {
      var field = input.fields().get(column.source());
      require(field != null && field.required(), "OUTPUT_FIELD_MISSING");
      var type = field.type() instanceof ValueType.NullableType nullable ? nullable.type() : field.type();
      require(column.type().equals(type), "OUTPUT_FIELD_TYPE");
      require(Objects.equals(column.unit(), field.unit()), "OUTPUT_FIELD_UNIT");
    }

    var requirements = new NodeRequirements(
        new NodeRequirements.Partition(new Identity(input.keySemantics().kind()), input.keySemantics()),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("sampling"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(),
        new Identity(mapping.mode()), new Identity("standard"));
    return new ResolvedNode(context.nodeId(), TYPE, binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), Map.of(), List.of(), requirements, Map.of(mapping.target(), destination.contentDigest()),
        Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  @Override public ReceiptOutput create(ResolvedNode node, OperatorContext context) {
    var mapping = OutputMapping.read(context.config());
    var resource = mapping.resource(context.resources());
    require(TYPE.equals(node.operatorType()) && node.packageDigest().equals(context.packageDigest())
        && node.nodeId().equals(context.nodeId()) && node.canonicalConfig().equals(context.config())
        && node.portShape().equals(describePorts(context.config()))
        && node.fixedDependencies().equals(Map.of(mapping.target(), resource.contentDigest())),
        "OUTPUT_BINDING_MISMATCH");

    return new Sink(mapping, OutputObjects.allowed(resource));
  }

  private record Sink(OutputMapping mapping, Set<Identity> objects) implements ReceiptOutput {
    public void open() {}
    public void close() {}

    public void onResult(InputEvent input, Consumer<Intent> intents) {
      var event = input.event();
      require(input.inputPortId().equals("result") && event.recordKind().equals(mapping.structure().name())
          && event.entityKey() instanceof TextValue key && objects.contains(new Identity(key.value()))
          && event.change() instanceof RecordChange.Append
          && QUALITY.containsAll(event.quality().flags()), "OUTPUT_INPUT_MISMATCH");

      var projected = new TreeMap<String, PublicValue>();
      for (var field : mapping.fields()) {
        var value = event.payload().values().get(field.source());
        require(value != null, "OUTPUT_FIELD_MISSING");
        projected.put(field.name(), value);
      }

      // 显式 null 随意图交由宿主撤销本分支的有效性，不能继续周期转发旧值。
      var value = new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
          new ObjectValue(projected), event.quality(), event.change());
      intents.accept(new Intent(mapping.version(), mapping.target(), mapping.revision(),
          new EventRecord(event.eventId(), value, event.trace())));
    }
  }
}
