package io.gewu.platform.worker.publication;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 已准入的结果边。宿主按权威资源复核对象、绑定和配额，包不能自行选择目标或提交任意正文。 */
public final class PublicationPlan {
  public enum Mode { EVERY_RESULT, ON_CHANGE, PERIODIC }

  final Partition partition;
  final Identity node;
  final Identity object;
  final Target target;
  final boolean point;
  final Mode mode;
  final boolean repeat;
  final long period;
  final long maxMembers;
  final long maxBytes;
  final long minInterval;
  final PackageDigest scope;
  final Map<String, String> units;
  final Set<String> compare;
  final ValueType.ObjectType fields;
  private final Map<String, String> mapping;
  private final InputContracts.Binding source;

  public PublicationPlan(Partition partition, ResolvedNode resolved, InputContracts.Binding source,
      ResourceSnapshot binding) {
    this(partition, resolved, source, binding, null);
  }

  public PublicationPlan(Partition partition, ResolvedNode resolved, InputContracts.Binding source,
      ResourceSnapshot binding, Identity subject) {
    this(partition, resolved, source, binding, subject, null);
  }

  public PublicationPlan(Partition partition, ResolvedNode resolved, InputContracts.Binding source,
      ResourceSnapshot binding, Identity subject, io.gewu.platform.plan.SamplingActivation.Origin origin) {
    this.partition = partition;
    this.node = resolved.nodeId();
    this.source = source;
    var config = resolved.canonicalConfig().value();
    var resource = binding.description();
    this.target = new Target(new Identity(text(config, "target")), new Revision(text(config, "bindingRevision")));
    this.object = subject == null ? new Identity(text(resource, "objectId")) : subject;
    require(OutputObjects.allowed(binding).contains(object), "OUTPUT_OBJECT_DENIED");
    this.point = text(config, "kind").equals("POINT");
    this.mode = Mode.valueOf(text(config, "publish"));

    require(partition.spaceId().value().equals(text(resource, "spaceId"))
        && partition.version().value().equals(text(config, "ruleVersion"))
        && binding.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        && binding.resourceId().equals(target.targetId())
        && text(resource, "bindingRevision").equals(target.bindingVersion().value())
        && text(resource, "kind").equals(point ? "POINT" : "HTTP")
        && text(resource, "kind").equals(text(config, "kind"))
        && binding.permittedActions().contains(point ? "point.write" : "result.publish")
        && resolved.fixedDependencies().equals(Map.of(target.targetId(), binding.contentDigest())),
        "OUTPUT_BINDING_MISMATCH");

    var port = resolved.portShape().require("result");
    var structure = text(config, "structure");
    require(source.upstreamNodeId().value().equals(text(config, "sourceNode"))
        && source.upstreamPortId().equals(text(config, "sourcePort"))
        && source.contract().recordKinds().equals(Set.of(structure))
        && PlanningContractChecks.compare(port.requirement(), source.contract()) == null
        && resolved.requirements().publicationProfile().value().equals(mode.name()), "OUTPUT_SOURCE_MISMATCH");

    var configured = ((ListValue) config.field("fields").value()).values();
    var declared = ((ObjectValue) resource.field("fields").value()).values();
    var names = new HashMap<String, String>();
    var types = new TreeMap<String, ValueType.FieldSpec>();
    var unitCodes = new TreeMap<String, String>();
    int arrays = 0;
    for (var entry : configured) {
      var field = (ObjectValue) entry;
      String name = text(field, "name");
      String from = text(field, "source");
      var upstream = source.contract().fields().get(from);
      require(upstream != null && upstream.required() && names.put(name, from) == null
          && field.field("spec").value().equals(declared.get(name)), "OUTPUT_TARGET_FIELDS");
      var type = upstream.type() instanceof ValueType.NullableType nullable ? nullable.type() : upstream.type();
      if (type instanceof ValueType.ArrayType array && array.elementType() instanceof ValueType.ObjectType) arrays++;
      else require(type instanceof ValueType.Primitive || type instanceof ValueType.DecimalType, "OUTPUT_SCALAR_TYPE");
      types.put(name, new ValueType.FieldSpec(type, true));
      if (upstream.unit() != null) unitCodes.put(name, upstream.unit());
    }
    this.mapping = Map.copyOf(names);
    this.fields = new ValueType.ObjectType(types);
    this.units = Collections.unmodifiableMap(unitCodes);
    boolean collection = structure.equals("COLLECTION");
    require(!names.isEmpty() && declared.size() == names.size() && arrays == (collection ? 1 : 0),
        "OUTPUT_TARGET_FIELDS");
    require(!point || !collection && names.size() == 1 && mode == Mode.EVERY_RESULT, "POINT_SCALAR_REQUIRED");

    var selected = new TreeSet<String>();
    if (mode == Mode.ON_CHANGE) {
      for (var key : ((ListValue) config.field("compare").value()).values())
        require(selected.add(((TextValue) key).value()), "OUTPUT_COMPARE_FIELDS");
      require(!selected.isEmpty() && names.keySet().containsAll(selected), "OUTPUT_COMPARE_FIELDS");
    }
    this.compare = Collections.unmodifiableSet(selected);
    this.period = mode == Mode.PERIODIC ? positive(config, "periodMillis") : 0;
    this.repeat = !config.field("repeat").present() || ((BooleanValue) config.field("repeat").value()).value();
    require(!collection || new BooleanValue(true).equals(resource.values().get("acceptsMembers")),
        "OUTPUT_ARRAY_UNSUPPORTED");
    this.maxMembers = collection ? positive(resource, "maxMembers") : 0;
    this.maxBytes = collection ? positive(resource, "maxBytes") : Long.MAX_VALUE;
    this.minInterval = collection ? positive(resource, "minIntervalMillis") : 0;
    require(period == 0 || period >= minInterval, "OUTPUT_RATE_LIMIT");
    this.scope = PlanningFingerprint.of("publication-state-v1", List.of(partition.spaceId(), partition.runScope(),
        origin == null ? partition.version() : origin.version(), partition.stageId(), partition.partitionId(),
        node, object, target.targetId(), target.bindingVersion(), resolved.packageDigest(),
        origin == null ? resolved.configFingerprint() : origin.config(), binding.contentDigest()));
    if (origin != null) require(origin.node().equals(node), "OUTPUT_STATE_MISMATCH");
  }

  private static long positive(ObjectValue value, String key) {
    long limit = ((DecimalValue) value.field(key).value()).value().longValueExact();
    require(limit > 0, "OUTPUT_LIMIT_REQUIRED");
    return limit;
  }

  private static String text(ObjectValue object, String key) {
    return ((TextValue) object.field(key).value()).value();
  }

  static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }

  void verifyResult(Result result) {
    require(result.spaceId().equals(partition.spaceId()) && result.runScope().equals(partition.runScope())
        && result.nodeId().equals(source.upstreamNodeId()) && result.portId().value().equals(source.upstreamPortId())
        && result.trigger().groupId().equals(object), "OUTPUT_RESULT_MISMATCH");
  }

  void verifyInput(Result result, EventRecord event) {
    verifyResult(result);
    require(result.outputId().equals(event.eventId()) && event.entityKey().equals(new TextValue(object.value())),
        "OUTPUT_RESULT_MISMATCH");
    new EventRecordJsonCodec().requireContract(event, source.contract());
  }

  ObjectValue verifyIntent(EventRecord event, ReceiptOutput.Intent intent) {
    var mapped = intent.result();
    require(intent.ruleVersion().equals(partition.version()) && intent.target().equals(target.targetId())
        && intent.bindingRevision().equals(target.bindingVersion()) && mapped.eventId().equals(event.eventId())
        && mapped.eventTime().equals(event.eventTime()) && mapped.entityKey().equals(event.entityKey())
        && mapped.recordKind().equals(event.recordKind()) && mapped.quality().equals(event.quality())
        && mapped.change().equals(event.change()) && mapped.payload().values().keySet().equals(mapping.keySet()),
        "OUTPUT_INTENT_MISMATCH");
    mapping.forEach((name, from) -> require(mapped.payload().field(name).value().equals(event.payload().values().get(from)),
        "OUTPUT_INTENT_MISMATCH"));
    return mapped.payload();
  }

  /** 行可同时含本次公式和历史保留值。仅按源字段标识取原时间，重命名后随目标字段输出。 */
  Map<String, TimestampValue> originalTimes(EventRecord event) {
    return originalTimes(event, mapping);
  }

  static Map<String, TimestampValue> originalTimes(EventRecord event, Map<String, String> mapping) {
    if (!event.recordKind().equals("ROW") || !event.payload().field("fieldTimes").present()) return Map.of();
    var bySource = new HashMap<String, TimestampValue>();
    for (var item : ((ListValue) event.payload().field("fieldTimes").value()).values()) {
      var row = (ObjectValue) item;
      var at = (TimestampValue) row.field("at").value();
      require(bySource.put(text(row, "field"), at) == null, "OUTPUT_DUPLICATE_FIELD_TIME");
    }
    var times = new TreeMap<String, TimestampValue>();
    mapping.forEach((name, from) -> {
      require(bySource.containsKey(from), "OUTPUT_MISSING_FIELD_TIME");
      times.put(name, bySource.get(from));
    });
    return times;
  }
}
