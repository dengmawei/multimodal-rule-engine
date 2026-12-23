package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 资产方持有完整快照。仅向精确审批的节点投影所选测点、属性或分组，草稿不提供权限和成员。 */
final class SamplingAssets {
  private SamplingAssets() {}

  static boolean requiresSnapshot(String type, String config) {
    return switch (type) {
      case "asset.input", "relation.group", "collection.statistics" -> true;
      case "field.arithmetic" -> GraphDocuments.read(config).has("snapshot");
      default -> false;
    };
  }

  static String referenceField(String type) {
    return switch (type) {
      case "relation.group", "collection.statistics" -> "relation";
      default -> "snapshot";
    };
  }

  static ResourceSnapshot project(String type, String json, MultiRoleSnapshot snapshot) {
    if (snapshot == null) return null;
    var config = GraphDocuments.read(json);
    var field = referenceField(type);
    if (!config.path(field).isString()) return null;
    var resource = config.path(field).asString();
    if ("relation".equals(field)) {
      try {
        return membership(new Identity(resource), snapshot);
      } catch (IllegalArgumentException invalid) {
        return null;
      }
    }
    if (!snapshot.ref().groupId().value().equals(resource)) return null;

    boolean source = "asset.input".equals(type);
    var selected = new HashSet<String>();
    for (var row : config.path(source ? "roles" : "attributes")) selected.add(row.path("id").asString(""));
    var assets = new TreeMap<String, PublicValue>();
    var content = snapshot.content();
    content.members().forEach((asset, member) -> {
      var points = new TreeMap<String, PublicValue>();
      var attributes = new TreeMap<String, PublicValue>();
      if (source) {
        content.bindings().get(asset).forEach((role, binding) -> {
          if (!selected.contains(role.value())) return;
          var template = content.componentRoles().get(role);
          var stream = binding.stream();
          points.put(role.value(), new ObjectValue(Map.of(
              "id", new TextValue(binding.point().businessPointId().value()),
              "point", new TextValue(template.pointCode().value()),
              "unit", new TextValue(template.unit()), "type", new TextValue(template.type().toString()),
              "device", new TextValue(binding.point().deviceId().value()),
              "space", new TextValue(stream.spaceId().value()),
              "source", new TextValue(stream.sourceInstanceId().value()),
              "stream", new TextValue(stream.streamId().value()),
              "revision", new TextValue(stream.streamRevision().value()),
              "parser", new TextValue(stream.parserRevision().value()))));
        });
      } else {
        member.attributes().forEach((id, attribute) -> {
          if (selected.contains(id.value())) attributes.put(id.value(), new ObjectValue(Map.of(
              "unit", new TextValue(attribute.unit()), "value", attribute.value())));
        });
      }
      assets.put(asset.value(), new ObjectValue(Map.of(
          "points", new ObjectValue(points), "attributes", new ObjectValue(attributes))));
    });
    return new ResourceSnapshot(snapshot.ref().groupId(), ResourceSnapshot.Kind.RELATION,
        snapshot.ref().contentDigest(), new ObjectValue(assets), Set.of(source ? "readPoints" : "readAttributes"));
  }

  /** v2 成员表已按资产去重。仅有归属关系不能证明独立贡献，故不签发任何 sum 权限。 */
  private static ResourceSnapshot membership(Identity id, MultiRoleSnapshot snapshot) {
    var ref = snapshot.ref();
    var content = snapshot.content();
    var members = new TreeMap<String, PublicValue>();
    content.members().keySet().forEach(member -> members.put(member.value(), new Int32Value(1)));
    var roles = new TreeMap<String, PublicValue>();
    content.componentRoles().forEach((role, template) -> {
      if (template.type() != ValueType.Primitive.FLOAT64) return;
      var points = new TreeMap<String, PublicValue>();
      content.bindings().forEach((asset, bindings) -> points.put(asset.value(),
          new TextValue(bindings.get(role).point().businessPointId().value())));
      roles.put(role.value(), new ObjectValue(Map.of(
          "unit", new TextValue(template.unit()), "points", new ObjectValue(points))));
    });
    var evidence = "member-relation-v1\n" + ref.contentDigest().value() + "\n";
    return new ResourceSnapshot(id, ResourceSnapshot.Kind.RELATION,
        PackageDigest.ofBytes(evidence.getBytes(StandardCharsets.UTF_8)),
        new ObjectValue(Map.of("group", new TextValue(ref.groupId().value()), "members", new ObjectValue(members),
            "bindingDigest", new TextValue(ref.contentDigest().value()), "roles", new ObjectValue(roles))),
        Set.of("readMembers"));
  }
}
