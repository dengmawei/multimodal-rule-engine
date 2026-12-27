package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.eventcount.CountSpec.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 一条已按冻结组路由的追加动作流。外层传输身份、告警生命周期和业务事件身份各有独立职责。 */
public final class EventCount implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final ManagedProfile PROFILE = new ManagedProfile(ManagedProfile.Entry.EVENT,
      ManagedProfile.Clocks.EVENT_TIME, Set.of(ManagedProfile.Storage.WINDOW, ManagedProfile.Storage.MAP));
  static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", PROFILE.capability());
  static final EventContract.KeySemantics GROUP =
      new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key"));
  static final Set<String> INPUT_QUALITY = Set.of("GOOD", "DERIVED", "ORIGINAL_VALID");
  static final Set<String> OUTPUT_QUALITY = Set.of("DERIVED", "UNKNOWN");
  private static final ValueType OPTIONAL_TEXT = new ValueType.NullableType(STRING);

  static Map<String, ValueType> baseFields() {
    var fields = new LinkedHashMap<String, ValueType>();
    for (String name : List.of("runScope", "nodeId", "groupId", "branch", "phase")) fields.put(name, STRING);
    for (String name : List.of("startMillis", "endMillis", "revision", "inputs", "unique", "duplicates", "conflicts"))
      fields.put(name, INT64);
    return fields;
  }

  private static EventContract output(CountSpec spec) {
    var types = baseFields();
    for (var item : spec.items()) {
      types.put(item.field(), new ValueType.NullableType(INT64));
      types.put(item.field() + "Status", STRING);
    }
    var fields = new TreeMap<String, EventContract.Field>();
    types.forEach((name, type) -> fields.put(name, new EventContract.Field(type, true, null, null)));
    return new EventContract(new Identity("event-count"), Set.of("event-count"), fields, GROUP,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), true), OUTPUT_QUALITY);
  }

  private static List<FieldRequirement> inputs(CountSpec spec) {
    var fields = new ArrayList<FieldRequirement>();
    for (var name : List.of("groupId", "producerId", "scopeId", "eventId", "transition"))
      fields.add(new FieldRequirement(name, STRING, false));
    fields.add(new FieldRequirement("episodeId", STRING, true));
    fields.add(new FieldRequirement("objectId", STRING, true));
    fields.add(new FieldRequirement("effectiveTime", TIMESTAMP, false));
    spec.items().stream().map(Item::condition).filter(Objects::nonNull).distinct()
        .forEach(name -> fields.add(new FieldRequirement(name, STRING, false)));
    return List.copyOf(fields);
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      parse(config.value());
      return new ValidationResult(List.of());
    } catch (Invalid invalid) {
      return new ValidationResult(List.of(invalid.diagnostic));
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = parse(config.value());
    return new PortShape(List.of(
        new PortContract("in", Direction.INPUT, "input", new Cardinality(1, 1),
            new EventRequirement(Set.of("business-event"), Set.of(APPEND), EVENT_TIME, inputs(spec),
                INPUT_QUALITY, false), OutputRule.NONE, null),
        new PortContract("out", Direction.OUTPUT, "output", new Cardinality(1, 32),
            new EventRequirement(Set.of("event-count"), Set.of(APPEND), EVENT_TIME, List.of(),
                OUTPUT_QUALITY, false), OutputRule.RESOLVED, null)));
  }

  private static void checkInput(InputContracts inputs, PortShape ports) {
    var edges = inputs.byPort().getOrDefault("in", List.of());
    require(edges.size() == 1 && inputs.byPort().size() == 1, "/in", "只接受一条事件流");
    var input = edges.get(0).contract();
    var time = input.timeSemantics();
    require(input.recordKinds().equals(Set.of("business-event")) && input.keySemantics().equals(GROUP)
        && input.changeSemantics().modes().equals(Set.of(APPEND)) && INPUT_QUALITY.containsAll(input.qualityCodes()),
        "/in", "只接受按冻结机组归属的有效追加动作");
    require(time.domain() == EVENT_TIME && "eventTime".equals(time.field()) && time.quantumNanos() == 1_000_000
        && "effectiveTime".equals(time.businessTimeFields().get("effective")),
        "/in/effectiveTime", "需要按毫秒生效时间交接");
    for (var wanted : ports.require("in").requirement().fields()) {
      var field = input.fields().get(wanted.path());
      var type = field == null ? null : field.type();
      if (type instanceof ValueType.NullableType n && wanted.nullable()) type = n.type();
      require(field != null && field.required() && wanted.type().equals(type) && field.unit() == null,
          "/in/" + wanted.path(), "缺少业务字段或类型不符");
    }
  }

  private static ValueType.FieldSpec required(ValueType type) {
    return new ValueType.FieldSpec(type, true);
  }

  /** 保留原始贡献和首个冲突副本。每个窗口只存接管计数，精确对象集合从同一份有界事实重建。 */
  static List<StateDescriptor> states(Identity node, CountSpec spec) {
    var fact = new ValueType.ObjectType(Map.of(
        "time", required(INT64), "action", required(STRING), "object", required(OPTIONAL_TEXT),
        "episode", required(OPTIONAL_TEXT), "conditions", required(new ValueType.ArrayType(STRING))));
    var evidence = new ValueType.ObjectType(Map.of(
        "original", required(fact), "conflict", required(new ValueType.NullableType(fact))));
    var counts = new ValueType.ObjectType(Map.of(
        "inputs", required(INT64), "duplicates", required(INT64), "conflicts", required(INT64)));
    var codec = new Identity("public-value-json");
    var version = new Revision("1");
    var cleanup = StateDescriptor.CleanupPolicy.retained();
    return List.of(
        new StateDescriptor(node, "events", StateDescriptor.Kind.MAP, GROUP, evidence, STRING, null,
            codec, version, cleanup, new StateDescriptor.ResourceLimit(12288, spec.maxEvents())),
        new StateDescriptor(node, "period", StateDescriptor.Kind.VALUE, GROUP, counts, null, ManagedTime.WINDOW_NAMESPACE,
            codec, version, cleanup, new StateDescriptor.ResourceLimit(256, 1)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var ports = describePorts(config);
    var spec = parse(config.value());
    var diagnostics = new ArrayList<Diagnostic>();
    try {
      checkInput(inputs, ports);
    } catch (Invalid invalid) {
      diagnostics.add(invalid.diagnostic);
    }
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("groups"), GROUP),
        new NodeRequirements.Time(EVENT_TIME, new Identity("effective-ms"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), ports, Map.of("out", output(spec)), states(context.nodeId(), spec),
        requirements, Map.of(), CAPS, diagnostics);
  }

  @Override public EventCounter create(ResolvedNode node, OperatorContext context) {
    var spec = parse(node.canonicalConfig().value());
    if (!node.requiredCapabilities().equals(CAPS) || !node.stateDescriptors().equals(states(node.nodeId(), spec))
        || !node.diagnostics().isEmpty()) throw new IllegalArgumentException("EVENT_COUNT_PLAN_MISMATCH");
    return new EventCounter(spec, node.stateDescriptors(), context);
  }
}
