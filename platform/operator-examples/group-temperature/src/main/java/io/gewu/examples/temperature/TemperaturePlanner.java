package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePorts.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 端口由 definition 固定。配置只提供资源引用，发布和启动都必须由宿主重新提供已授权的材料。 */
abstract class TemperaturePlanner implements OperatorPlanner {
  final String role;
  final String type;

  TemperaturePlanner(String role, String type) {
    this.role = role;
    this.type = type;
  }

  static void require(boolean condition) {
    if (!condition) throw new IllegalArgumentException("TEMPERATURE_CONTRACT_MISMATCH");
  }

  static String text(ObjectValue object, String key) {
    return ((TextValue) object.field(key).value()).value();
  }

  static List<PublicValue> list(ObjectValue object, String key) {
    return ((ListValue) object.field(key).value()).values();
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      // 类型、必填项及枚举由宿主按随包 schema 先行检查，这里补充跨字段约束。
      var value = config.value();
      if (role.equals("associate") || role.equals("input")) {
        var snapshot = (ObjectValue) value.field("snapshot").value();
        new Revision(text(snapshot, "revision"));
        new PackageDigest(text(snapshot, "contentDigest"));
        new Identity(text(snapshot, "spaceId"));
        new Identity(text(snapshot, "groupId"));
        if (role.equals("input")) {
          new Revision(text(value, "parserRevision"));
          new Revision(text(value, "streamRevision"));
        }
        if (role.equals("associate")) {
          require(text(snapshot, "groupId").equals(text(value, "groupId")));
          var members = list(value, "members");
          require(members.size() == 2 && !members.get(0).equals(members.get(1)));
        }
      } else if (role.equals("output")) {
        new Identity(text(value, "ruleVersion"));
        var ids = new HashSet<Identity>();
        for (var item : list(value, "targets")) {
          require(ids.add(new Identity(text((ObjectValue) item, "id"))));
          new Revision(text((ObjectValue) item, "bindingRevision"));
        }
      }
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | IllegalStateException | ClassCastException invalid) {
      return new ValidationResult(List.of(new Diagnostic("INVALID_TEMPERATURE_CONFIG", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "请检查快照、机组成员和目标绑定修订。", null, false, null)));
    }
  }

  Map<Identity, PackageDigest> dependencies(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    if (role.equals("mean")) return Map.of();
    if (role.equals("output")) {
      var dependencies = new TreeMap<Identity, PackageDigest>(Comparator.comparing(Identity::value));
      for (var item : list(config, "targets")) {
        var target = (ObjectValue) item;
        var id = new Identity(text(target, "id"));
        var binding = resources.get(id);
        require(binding != null && binding.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
            && binding.permittedActions().contains("result.publish")
            && text(target, "bindingRevision").equals(text(binding.description(), "bindingRevision")));
        dependencies.put(id, binding.contentDigest());
      }
      return dependencies;
    }

    var ref = (ObjectValue) config.field("snapshot").value();
    var group = new Identity(text(ref, "groupId"));
    var relation = resources.get(group);
    require(relation != null && relation.kind() == ResourceSnapshot.Kind.RELATION
        && relation.permittedActions().contains("group.read")
        && relation.contentDigest().value().equals(text(ref, "contentDigest")));
    var description = relation.description();
    for (var key : List.of("spaceId", "revision")) require(text(ref, key).equals(text(description, key)));
    var points = (ObjectValue) description.field("points").value();
    require(points.values().size() == 2);
    if (role.equals("input")) {
      require(relation.permittedActions().contains("stream.read"));
      for (var key : List.of("sourceInstanceId", "streamId", "streamRevision", "parserRevision",
          "fieldPath", "templatePointId")) require(text(config, key).equals(text(description, key)));
    } else {
      for (var asset : list(config, "members")) require(points.field(((TextValue) asset).value()).present());
    }
    return Map.of(group, relation.contentDigest());
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    require(binding.operatorType().equals(type) && validateConfig(config).valid());
    var dependencies = dependencies(config.value(), context.resources());
    boolean source = role.equals("input");
    boolean keyed = role.equals("associate");
    var partition = source ? new NodeRequirements.Partition(new Identity("assets"), ASSET)
        : new NodeRequirements.Partition(new Identity("groups"), GROUP);
    var requirements = new NodeRequirements(partition, new NodeRequirements.Time(
        EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        new Identity("every-result"), new Identity("standard"));
    // 15 秒是成员的业务有效期。物理 TTL 不得整组清除状态。
    List<StateDescriptor> states = keyed ? List.of(new StateDescriptor(context.nodeId(), "latestByAsset",
        StateDescriptor.Kind.MAP, GROUP, MEMBER, ValueType.Primitive.STRING, null, new Identity("public-value-json"),
        new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(16384, 2)))
        : List.of();
    return new ResolvedNode(context.nodeId(), type, binding.packageDigest(), config, binding.configFingerprint(),
        PORTS.get(role), OUTPUTS.get(role), states, requirements, dependencies,
        keyed ? Set.of("KEYED_STATE_V1") : Set.of(), List.of());
  }

  void verify(ResolvedNode node, OperatorContext context) {
    require(type.equals(node.operatorType()) && node.packageDigest().equals(context.packageDigest())
        && node.nodeId().equals(context.nodeId()) && node.canonicalConfig().equals(context.config())
        && dependencies(context.config().value(), context.resources()).equals(node.fixedDependencies()));
  }
}
