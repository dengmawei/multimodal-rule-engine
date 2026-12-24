package io.gewu.platform.control.domain;

import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.NodeSpec;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.SamplingPlan.Route;
import java.util.*;
import java.util.regex.Pattern;

/** 只沿冻结路由向上追溯。节点和端口标识算子实例，空间内的实际资产与业务点标识图顶点。 */
public final class PointDependencies {
  private final Map<String, NodeSpec> nodes = new HashMap<>();
  private final Map<String, List<Route>> incoming = new HashMap<>();
  private final String space;

  public PointDependencies(String space, ExecutionPlan plan) {
    this.space = space;
    for (var spec : plan.nodes()) nodes.put(spec.resolved().nodeId().value(), spec);
    for (var route : SamplingPlan.compile(plan).routes())
      incoming.computeIfAbsent(route.toNode(), ignored -> new ArrayList<>()).add(route);
  }

  public record Field(String nodeId, String portId, String fieldId, String targetField) {}

  public Field output(String sink) {
    var routes = incoming.get(sink);
    if (routes == null || routes.size() != 1 || routes.get(0).fields().size() != 1) throw unresolved();
    var route = routes.get(0);
    var field = route.fields().get(0);
    if (field.targetField() == null) throw unresolved();
    return new Field(route.fromNode(), route.fromPort(), field.fieldId(), field.targetField());
  }

  private record Need(String node, String port, Set<String> fields, Set<Kind> effects, String asset) {}

  /** 汇合前按实际键隔离分支。相同来源允许同时承担数值、时效、触发及状态职责。 */
  public List<Input> inputs(Field output, String asset) {
    var queue = new ArrayDeque<Need>();
    queue.add(new Need(output.nodeId, output.portId, Set.of(output.fieldId), Set.of(Kind.TRIGGER), asset));
    var seen = new HashSet<Need>();
    var result = new LinkedHashSet<Input>();
    while (!queue.isEmpty()) {
      var need = queue.remove();
      if (!seen.add(need)) continue;
      var spec = nodes.get(need.node);
      var node = spec.resolved();
      var config = node.canonicalConfig().value();
      var routes = incoming.getOrDefault(need.node, List.of());
      var effects = EnumSet.noneOf(Kind.class);
      effects.addAll(need.effects);
      if (!node.stateDescriptors().isEmpty()) effects.add(Kind.STATE);

      switch (node.operatorType()) {
        case "asset.input" -> {
          var source = spec.resourceSnapshots().values().iterator().next();
          var member = object(source.description().values().get(need.asset));
          var points = object(member.values().get("points"));
          var point = object(points.values().get(need.port));
          if (!space.equals(text(point, "space"))) throw new SecurityException("SCOPE_DENIED");
          var key = new Key(need.asset, text(point, "id"));
          if (!need.fields.isEmpty()) effects.add(Kind.VALUE);
          for (var effect : effects) result.add(new Input(key, effect, need.port));
        }
        case "asset.associate", "asset.periodic" -> {
          // 即便公式不使用某一角色，缺数或过期也会阻断整行。指定触发时其余角色只更新状态。
          var roles = new HashMap<String, String>();
          for (var row : rows(config, "roles")) roles.put(text(row, "id"), text(row, "field"));
          if (!roles.keySet().containsAll(need.fields) || roles.size() != routes.size()) throw unresolved();
          var trigger = config.values().containsKey("trigger") ? text(config, "trigger") : "any";
          for (var route : routes) {
            var role = route.toPort();
            if (!roles.containsKey(role)) throw unresolved();
            var kinds = effects.clone();
            kinds.addAll(EnumSet.of(Kind.REQUIRED, Kind.VALIDITY));
            if (!triggers(trigger, config, role)) kinds.remove(Kind.TRIGGER);
            var selected = need.fields.contains(role) ? Set.of(roles.get(role)) : Set.<String>of();
            queue.add(upstream(route, selected, kinds, need.asset));
          }
        }
        case "field.arithmetic" -> queue.add(upstream(single(routes),
            operands(config, need.fields), effects, need.asset));
        case "collection.statistics" -> queue.add(upstream(single(routes),
            need.fields.isEmpty() ? Set.of() : Set.of(text(config, "field")), effects, need.asset));
        case "relation.group" -> {
          // 组级写点可属于独立计量资产。只有冻结关系的成员参与，不能展开整个空间。
          var relation = spec.resourceSnapshots().values().iterator().next();
          var members = object(relation.description().values().get("members"));
          effects.addAll(EnumSet.of(Kind.MEMBER, Kind.VALIDITY));
          for (var id : new TreeSet<>(members.values().keySet()))
            queue.add(upstream(single(routes), need.fields, effects, id));
        }
        default -> throw unresolved();
      }
    }
    if (result.isEmpty()) throw unresolved();
    return List.copyOf(result);
  }

  private static Route single(List<Route> routes) {
    if (routes.size() != 1) throw unresolved();
    return routes.get(0);
  }

  private static Need upstream(Route route, Set<String> fields, Set<Kind> effects, String asset) {
    return new Need(route.fromNode(), route.fromPort(), fields, Set.copyOf(effects), asset);
  }

  static boolean triggers(String mode, ObjectValue config, String role) {
    return switch (mode) {
      case "any" -> true;
      case "specified" -> role.equals(text(config, "triggerRole"));
      case "periodic" -> false;
      default -> throw unresolved();
    };
  }

  // 已由四则算子验证的表达式只含数字、运算符、字段和 $属性。常量与属性不产生点值边。
  private static final Pattern NAME = Pattern.compile("\\$?[\\p{L}_][\\p{L}\\p{Nd}_]*");

  static Set<String> operands(ObjectValue config, Set<String> fields) {
    var selected = new HashSet<>(fields);
    for (var formula : rows(config, "formulas")) {
      if (!selected.remove(text(formula, "id"))) continue;
      var names = NAME.matcher(text(formula, "expression"));
      while (names.find()) if (!names.group().startsWith("$")) selected.add(names.group());
    }
    return Set.copyOf(selected);
  }

  private static List<ObjectValue> rows(ObjectValue config, String key) {
    if (!(config.values().get(key) instanceof ListValue list)) throw unresolved();
    return list.values().stream().map(PointDependencies::object).toList();
  }

  private static ObjectValue object(PublicValue value) {
    if (value instanceof ObjectValue object) return object;
    throw unresolved();
  }

  private static String text(ObjectValue object, String key) {
    if (object.values().get(key) instanceof TextValue value) return value.value();
    throw unresolved();
  }

  private static IllegalArgumentException unresolved() {
    return new IllegalArgumentException("POINT_DEPENDENCY_UNRESOLVED");
  }
}
