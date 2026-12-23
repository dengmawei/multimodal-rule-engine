package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.gewu.examples.members.MemberPlan.*;
import static io.gewu.platform.contracts.ValueType.Primitive.FLOAT64;

/** 宿主按授权投影一份 v2 机组快照。目录提供可加定义和独立贡献身份，图配置不能自行授予。 */
public final class FrozenRelation {
  private FrozenRelation() {}

  public record Edge(Identity member, Identity group) {}

  public static ResourceSnapshot project(Identity resourceId, AssetBindingSnapshot.ReadScope scope,
      MultiRoleSnapshot snapshot, Collection<Edge> edges,
      Map<Identity, Map<Identity, Identity>> contributionsByTemplate) {
    var ref = snapshot.ref();
    check(scope.permits(ref), "RELATION_DENIED");

    var content = snapshot.content();
    var hits = new TreeMap<String, Integer>();
    for (var edge : edges) {
      check(ref.groupId().equals(edge.group()) && content.members().containsKey(edge.member()), "OUTSIDE_RELATION");
      hits.merge(edge.member().value(), 1, Integer::sum);
    }
    check(hits.size() == content.members().size(), "INCOMPLETE_RELATION");

    var actions = new HashSet<>(Set.of("readMembers"));
    var roles = new TreeMap<String, PublicValue>();
    var grants = new TreeSet<String>();
    content.componentRoles().forEach((role, template) -> {
      if (template.type() != FLOAT64) return;
      var contributions = contributionsByTemplate.get(template.templatePointId());
      if (contributions != null) {
        check(contributions.keySet().equals(content.members().keySet())
            && contributions.values().stream().allMatch(Objects::nonNull)
            && new HashSet<>(contributions.values()).size() == hits.size(), "DUPLICATE_OR_MISSING_CONTRIBUTION");
        actions.add("sum." + role.value());
        contributions.forEach((member, source) ->
            grants.add(template.templatePointId().value() + "/" + member.value() + "/" + source.value()));
      }

      var points = new TreeMap<String, PublicValue>();
      content.bindings().forEach((member, bindings) -> points.put(member.value(),
          new TextValue(bindings.get(role).point().businessPointId().value())));
      roles.put(role.value(), new ObjectValue(Map.of(
          "unit", new TextValue(template.unit()), "points", new ObjectValue(points))));
    });

    var members = new TreeMap<String, PublicValue>();
    hits.forEach((key, count) -> members.put(key, new Int32Value(count)));
    // 绑定摘要已含空间、组、修订、成员和来源。另固定可加定义与贡献映射，避免仅改目录授权后沿用旧计划。
    // Identity 禁止斜杠和换行，规范顺序与关系检索的返回顺序无关。重复命中次数仅供解释。
    var evidence = "member-relation-v1\n" + ref.contentDigest().value() + "\n" + String.join("\n", grants);
    var digest = PackageDigest.ofBytes(evidence.getBytes(StandardCharsets.UTF_8));
    return new ResourceSnapshot(resourceId, ResourceSnapshot.Kind.RELATION, digest,
        new ObjectValue(Map.of("group", new TextValue(ref.groupId().value()), "members", new ObjectValue(members),
            "bindingDigest", new TextValue(ref.contentDigest().value()), "roles", new ObjectValue(roles))), actions);
  }

  record Roster(ResourceSnapshot resource, String group, SortedSet<String> members) {
    String digest() { return resource.contentDigest().value(); }

    ObjectValue role(String field, String unit) {
      var roles = object(resource.description().values().get("roles"), "MISSING_ROLES");
      var role = object(roles.values().get(field), "MISSING_ROLE/" + field);
      check(text(role, "unit").equals(unit), "ROLE_UNIT/" + field);
      var points = object(role.values().get("points"), "MISSING_POINTS");
      check(points.values().keySet().equals(members), "INCOMPLETE_POINTS");
      return points;
    }

    boolean additive(String field) {
      return resource.permittedActions().contains("sum." + field);
    }
  }

  static Roster require(ConfigView config, Map<Identity, ResourceSnapshot> resources) {
    var id = new Identity(text(config.value(), "relation"));
    var resource = resources.get(id);
    check(resource != null && resource.resourceId().equals(id) && resource.kind() == ResourceSnapshot.Kind.RELATION
        && resource.permittedActions().contains("readMembers"), "RELATION_DENIED");

    var description = resource.description();
    var members = object(description.values().get("members"), "MISSING_MEMBERS").values();
    check(!members.isEmpty() && members.size() <= 256, "MEMBER_LIMIT");
    members.keySet().forEach(Identity::new);
    return new Roster(resource, text(description, "group"),
        Collections.unmodifiableSortedSet(new TreeSet<>(members.keySet())));
  }

  static Roster load(ResolvedNode node, OperatorContext context) {
    var roster = require(node.canonicalConfig(), context.resources());
    check(Map.of(roster.resource().resourceId(), roster.resource().contentDigest()).equals(node.fixedDependencies()),
        "RELATION_CHANGED");
    return roster;
  }
}
