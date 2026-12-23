package io.gewu.platform.plan;

import static io.gewu.platform.contracts.ManifestCapabilityRegistry.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningContractChecks;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/**
 * 从冻结节点和端口派生采样计划。读写、分区和状态均由节点持有，同包的两个实例没有共享槽位。
 * 对外只给出稳定引用和预算，不复制成员、属性、投递正文或授权凭据。
 */
public final class SamplingPlan {
  private SamplingPlan() {}

  public record Description(List<Node> nodes, List<Route> routes) {}
  public record Node(String nodeId, String stageId, Role role, String keyDomain, List<String> keyFields,
      String encoding, String publication, List<String> capabilities, List<State> states,
      long maxBytesPerKey, long maxEntriesPerKey, List<Access> reads, List<Access> writes) {}
  public record State(String name, String kind, String codec, String version, long maxBytes, long maxEntries) {}
  public record Access(String resourceId, String digest, String action, String bindingRevision) {}
  public record Route(String edgeId, String fromNode, String fromPort, String toNode, String toPort,
      Mode mode, String keyDomain, String relationId, List<Field> fields) {}
  public record Field(String fieldId, String type, boolean nullable, String unit, String meaning, String targetField) {}

  /** 与图诊断共用节点、边和输入端口定位，冻结读回失败也保留原业务原因码。 */
  public static final class Rejected extends IllegalArgumentException {
    public final String nodeId;
    public final String edgeId;
    public final String portId;

    private Rejected(String code, Identity node, EdgeSpec edge) {
      super(code);
      nodeId = node.value();
      edgeId = edge == null ? null : edge.edgeId().value();
      portId = edge == null ? null : edge.to().portId().value();
    }
  }

  public static boolean uses(ResolvedNode node) {
    return node.requiredCapabilities().contains(SAMPLING_GROUP_V1)
        || "sampling".equals(node.requirements().time().profile().value());
  }

  public static boolean uses(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(node -> uses(node.resolved()));
  }

  /** 只有冻结关系才可以把事件信封中的资产键换成组键，不能把同名字段当成分组证明。 */
  public static boolean groupsMembers(NodeSpec target, EventContract event) {
    var node = target.resolved();
    return uses(node) && target.role() == Role.OPERATOR
        && key("asset").equals(event.keySemantics())
        && key("group").equals(node.requirements().partition().keySemantics())
        && target.resourceSnapshots().values().stream().anyMatch(SamplingPlan::membership);
  }

  private static EventContract.KeySemantics key(String domain) {
    return new EventContract.KeySemantics(domain, List.of("entityKey"), new Identity("text"));
  }

  private static boolean membership(ResourceSnapshot snapshot) {
    return snapshot.kind() == ResourceSnapshot.Kind.RELATION && snapshot.permittedActions().contains("readMembers");
  }

  /** 按已验证的阶段执行顺序传递来源证明。汇合时拒绝混用旧修订，换键后按关系摘要隔离成员状态。 */
  public static Description compile(ExecutionPlan plan) {
    var nodes = new HashMap<Identity, NodeSpec>();
    plan.nodes().forEach(spec -> nodes.put(spec.resolved().nodeId(), spec));
    var incoming = new HashMap<Identity, List<EdgeSpec>>();
    var modes = new HashMap<Identity, Mode>();
    for (var exchange : plan.exchanges()) {
      var edge = exchange.edge();
      incoming.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
      modes.put(edge.edgeId(), exchange.mode());
    }
    var origins = new HashMap<Identity, PackageDigest>();
    var result = new ArrayList<Node>();
    var routes = new TreeMap<String, Route>();
    for (var stage : plan.stages()) {
      for (var edge : stage.internalEdges()) {
        incoming.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
        modes.put(edge.edgeId(), Mode.FORWARD);
      }
      for (var id : stage.nodeIds()) {
        var spec = nodes.get(id);
        var inputs = incoming.getOrDefault(id, List.of());
        result.add(describe(spec, stage.stageId(), inputs));

        PackageDigest origin = null;
        for (var edge : inputs) {
          var source = origins.get(edge.from().nodeId());
          if (source == null || origin != null && !origin.equals(source)) throw new Rejected("SAMPLING_SNAPSHOT_MISMATCH", id, edge);
          origin = source;
          var route = route(spec, edge, modes.get(edge.edgeId()));
          routes.put(route.edgeId(), route);
        }
        for (var resource : spec.resourceSnapshots().values()) {
          if (resource.kind() != ResourceSnapshot.Kind.RELATION) continue;
          if (membership(resource) && inputs.stream().anyMatch(edge -> groupsMembers(spec, edge.contract()))) {
            var description = resource.description().values();
            if (origin == null || !new TextValue(origin.value()).equals(description.get("bindingDigest"))
                || !(description.get("members") instanceof ObjectValue members) || members.values().isEmpty()
                || !(description.get("group") instanceof TextValue group) || group.value().isBlank())
              throw new Rejected("SAMPLING_MEMBERSHIP_MISMATCH", id, inputs.get(0));
          } else if (origin != null && !origin.equals(resource.contentDigest())) {
            throw new Rejected("SAMPLING_SNAPSHOT_MISMATCH", id, inputs.get(0));
          }
          origin = resource.contentDigest();
        }
        origins.put(id, origin);
      }
    }
    return new Description(List.copyOf(result), List.copyOf(routes.values()));
  }

  private static Node describe(NodeSpec spec, Identity stage, List<EdgeSpec> inputs) {
    var node = spec.resolved();
    var id = node.nodeId();
    var requirements = node.requirements();
    var partition = requirements.partition();
    var key = partition.keySemantics();
    var caps = node.requiredCapabilities();
    boolean sink = spec.role() == Role.SINK;
    if (!"sampling".equals(requirements.time().profile().value())
        || requirements.time().domain() != EventContract.TimeDomain.EVENT_TIME
        || requirements.asyncMode() != NodeRequirements.AsyncMode.NONE
        || key == null || !key.kind().equals(partition.keyDomain().value())
        || !key.equals(key(key.kind())) || !caps.contains("PORT_DISCOVERY_V1")
        || (!sink && !caps.contains(SAMPLING_GROUP_V1))
        || !Set.of("PORT_DISCOVERY_V1", SAMPLING_GROUP_V1, "KEYED_STATE_V1",
            BOUNDED_MAP_STATE_V1, MANAGED_VALUE_STATE_V1).containsAll(caps))
      throw new Rejected("SAMPLING_CAPABILITY_UNSUPPORTED", id, null);
    if ((spec.role() == Role.SOURCE) != inputs.isEmpty() || sink != node.outputContracts().isEmpty()
        || sink && inputs.size() != 1)
      throw new Rejected("SAMPLING_ROLE_MISMATCH", id, null);

    var reads = new ArrayList<Access>();
    var writes = new ArrayList<Access>();
    if (!node.fixedDependencies().keySet().equals(spec.resourceSnapshots().keySet())
        || spec.resourceSnapshots().size() > 1
        || spec.role() != Role.OPERATOR && spec.resourceSnapshots().isEmpty())
      throw new Rejected("SAMPLING_RESOURCE_REQUIRED", id, null);
    for (var entry : spec.resourceSnapshots().entrySet()) {
      var resource = entry.getValue();
      var target = resource.resourceId();
      if (!entry.getKey().equals(target) || !resource.contentDigest().equals(node.fixedDependencies().get(target))
          || resource.permittedActions().isEmpty())
        throw new Rejected("SAMPLING_RESOURCE_MISMATCH", id, null);
      for (var action : resource.permittedActions()) {
        boolean write = Set.of("point.write", "result.publish").contains(action);
        boolean read = switch (spec.role()) {
          case SOURCE -> action.equals("readPoints");
          case OPERATOR -> action.equals("readAttributes") || action.equals("readMembers")
              || action.startsWith("sum.") && membership(resource);
          case SINK -> false;
        };
        if (sink ? !write || resource.kind() != ResourceSnapshot.Kind.EXTERNAL_RESOURCE
            : !read || resource.kind() != ResourceSnapshot.Kind.RELATION)
          throw new Rejected("SAMPLING_ACCESS_MISMATCH", id, null);
        var revision = resource.description().values().get("bindingRevision");
        if (write && !(revision instanceof TextValue)) throw new Rejected("SAMPLING_TARGET_MISMATCH", id, null);
        (write ? writes : reads).add(new Access(target.value(), resource.contentDigest().value(), action,
            write ? ((TextValue) revision).value() : null));
      }
    }
    reads.sort(Comparator.comparing(Access::resourceId).thenComparing(Access::action));
    if (sink) {
      var config = node.canonicalConfig().value().values();
      var target = spec.resourceSnapshots().values().iterator().next();
      var description = target.description().values();
      var action = new TextValue("POINT").equals(config.get("kind")) ? "point.write" : "result.publish";
      if (!(config.get("kind") instanceof TextValue kind) || !Set.of("POINT", "HTTP").contains(kind.value())
          || !new TextValue(requirements.publicationProfile().value()).equals(config.get("publish"))
          || !new TextValue(target.resourceId().value()).equals(config.get("target"))
          || !target.permittedActions().equals(Set.of(action))
          || !Objects.equals(config.get("bindingRevision"), description.get("bindingRevision"))
          || !Objects.equals(config.get("kind"), description.get("kind")))
        throw new Rejected("SAMPLING_TARGET_MISMATCH", id, null);
    }

    // 采样宿主按节点和业务键分配预算。同一键的所有描述合计最多 16 KiB，不能把单项额度重复使用。
    long bytes = 0, entries = 0;
    var states = new ArrayList<State>();
    for (var state : node.stateDescriptors()) {
      var limit = state.resourceLimit();
      boolean map = state.kind() == StateDescriptor.Kind.MAP;
      if (state.kind() == StateDescriptor.Kind.LIST || state.namespaceSchema() != null
          || state.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE
          || !state.codecId().value().equals("public-value-json") || !state.stateFormatVersion().value().equals("1")
          || map && state.mapKeySchema() != ValueType.Primitive.STRING
          || !caps.containsAll(Set.of("KEYED_STATE_V1", map ? BOUNDED_MAP_STATE_V1 : MANAGED_VALUE_STATE_V1)))
        throw new Rejected("SAMPLING_STATE_UNSUPPORTED", id, null);
      if (states.size() >= 16 || limit.maximumBytes() > 16_384 - bytes || limit.maximumEntries() > (map ? 256 : 1))
        throw new Rejected("SAMPLING_STATE_LIMIT", id, null);
      bytes += limit.maximumBytes();
      entries += limit.maximumEntries();
      states.add(new State(state.stateName(), state.kind().name(), state.codecId().value(),
          state.stateFormatVersion().value(), limit.maximumBytes(), limit.maximumEntries()));
    }
    return new Node(id.value(), stage.value(), spec.role(), partition.keyDomain().value(), key.fields(),
        key.encoding().value(), requirements.publicationProfile().value(), caps.stream().sorted().toList(),
        List.copyOf(states), bytes, entries, List.copyOf(reads), List.copyOf(writes));
  }

  private static Route route(NodeSpec target, EdgeSpec edge, Mode mode) {
    var node = target.resolved();
    var id = node.nodeId();
    var partition = node.requirements().partition();
    var contract = edge.contract();
    String relation = null;
    if (!contract.keySemantics().equals(partition.keySemantics())) {
      if (mode != Mode.KEY_BY || !groupsMembers(target, contract) || target.resourceSnapshots().size() != 1)
        throw new Rejected("SAMPLING_PARTITION_MISMATCH", id, edge);
      relation = target.resourceSnapshots().keySet().iterator().next().value();
    }
    var input = node.portShape().ports().stream()
        .filter(port -> port.portId().equals(edge.to().portId().value())).findFirst().orElseThrow();
    var mismatch = PlanningContractChecks.compare(input.requirement(), contract);
    if (mismatch != null || contract.timeSemantics().quantumNanos() != 1_000_000
        || !contract.changeSemantics().modes().equals(Set.of(EventContract.ChangeMode.APPEND)))
      throw new Rejected("SAMPLING_FIELD_MISMATCH", id, edge);

    var names = new HashMap<String, String>();
    if (target.role() == Role.SINK) {
      var config = node.canonicalConfig().value().values();
      if (!new TextValue(edge.from().nodeId().value()).equals(config.get("sourceNode"))
          || !new TextValue(edge.from().portId().value()).equals(config.get("sourcePort"))
          || !(config.get("fields") instanceof ListValue columns))
        throw new Rejected("SAMPLING_FIELD_ORIGIN", id, edge);
      var resource = target.resourceSnapshots().values().iterator().next();
      if (!(resource.description().values().get("fields") instanceof ObjectValue specs)
          || specs.values().size() != columns.values().size())
        throw new Rejected("SAMPLING_FIELD_MISMATCH", id, edge);
      var destinations = new HashSet<String>();
      for (var column : columns.values()) {
        if (!(column instanceof ObjectValue item) || !(item.values().get("source") instanceof TextValue source)
            || !(item.values().get("name") instanceof TextValue name) || !destinations.add(name.value())
            || !specs.values().containsKey(name.value())
            || !specs.values().get(name.value()).equals(item.values().get("spec"))
            || names.put(source.value(), name.value()) != null)
          throw new Rejected("SAMPLING_FIELD_MISMATCH", id, edge);
      }
    }
    var fields = new TreeMap<String, Field>();
    for (var required : input.requirement().fields()) {
      var field = contract.fields().get(required.path());
      var destination = names.remove(required.path());
      if (target.role() == Role.SINK && destination == null) throw new Rejected("SAMPLING_FIELD_MISMATCH", id, edge);
      boolean nullable = field.type() instanceof ValueType.NullableType;
      var type = nullable ? ((ValueType.NullableType) field.type()).type() : field.type();
      String label = type instanceof ValueType.Primitive primitive ? primitive.name()
          : type instanceof ValueType.DecimalType decimal ? "DECIMAL:" + decimal.precision() + ":" + decimal.scale()
          : type instanceof ValueType.ArrayType ? "ARRAY" : "OBJECT";
      fields.put(required.path(), new Field(required.path(), label, nullable, field.unit(), field.meaning(), destination));
    }
    if (!names.isEmpty()) throw new Rejected("SAMPLING_FIELD_MISMATCH", id, edge);
    return new Route(edge.edgeId().value(), edge.from().nodeId().value(), edge.from().portId().value(),
        id.value(), edge.to().portId().value(), mode, partition.keyDomain().value(), relation, List.copyOf(fields.values()));
  }
}
