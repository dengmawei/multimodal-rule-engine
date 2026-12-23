package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static io.gewu.examples.fields.FieldPlan.*;

/** 宿主读取并授权 v2 快照后一次性投影。图配置只持有资源 ID，不接收自报的绑定或属性值。 */
public final class FrozenAssets {
  private FrozenAssets() {}

  public static ResourceSnapshot project(MultiRoleSnapshot snapshot, Set<String> actions) {
    var assets = new TreeMap<String, PublicValue>();
    var content = snapshot.content();
    content.members().forEach((asset, member) -> {
      var points = new TreeMap<String, PublicValue>();
      if (actions.contains("readPoints")) content.bindings().get(asset).forEach((role, binding) -> {
        var template = content.componentRoles().get(role);
        var stream = binding.stream();
        points.put(role.value(), new ObjectValue(Map.of(
            "id", new TextValue(binding.point().businessPointId().value()),
            "point", new TextValue(template.pointCode().value()),
            "unit", new TextValue(template.unit()),
            "type", new TextValue(template.type().toString()),
            "device", new TextValue(binding.point().deviceId().value()),
            "space", new TextValue(stream.spaceId().value()),
            "source", new TextValue(stream.sourceInstanceId().value()),
            "stream", new TextValue(stream.streamId().value()),
            "revision", new TextValue(stream.streamRevision().value()),
            "parser", new TextValue(stream.parserRevision().value()))));
      });
      var attributes = new TreeMap<String, PublicValue>();
      if (actions.contains("readAttributes")) member.attributes().forEach((id, attr) -> attributes.put(id.value(),
          new ObjectValue(Map.of("unit", new TextValue(attr.unit()), "value", attr.value()))));
      assets.put(asset.value(), new ObjectValue(Map.of(
          "points", new ObjectValue(points), "attributes", new ObjectValue(attributes))));
    });
    return new ResourceSnapshot(snapshot.ref().groupId(), ResourceSnapshot.Kind.RELATION,
        snapshot.ref().contentDigest(), new ObjectValue(assets), actions);
  }

  static ResourceSnapshot require(ConfigView config, Map<Identity, ResourceSnapshot> resources, String action) {
    var id = new Identity(text(config.value(), "snapshot"));
    var resource = resources.get(id);
    check(resource != null && resource.resourceId().equals(id) && resource.kind() == ResourceSnapshot.Kind.RELATION
        && resource.permittedActions().contains(action) && !resource.description().values().isEmpty(),
        "SNAPSHOT_DENIED/" + id.value());
    return resource;
  }

  static ResourceSnapshot load(ResolvedNode node, OperatorContext context, String action) {
    var resource = require(node.canonicalConfig(), context.resources(), action);
    check(resource.contentDigest().equals(node.fixedDependencies().get(resource.resourceId())), "SNAPSHOT_CHANGED");
    return resource;
  }

  static ObjectValue lookup(ResourceSnapshot snapshot, String asset, String section, String id) {
    var member = snapshot.description().values().get(asset);
    check(member instanceof ObjectValue, "UNKNOWN_ASSET/" + asset);
    var items = ((ObjectValue) member).values().get(section);
    check(items instanceof ObjectValue, "MISSING_SECTION/" + asset + "/" + section);
    var item = ((ObjectValue) items).values().get(id);
    check(item instanceof ObjectValue, "MISSING_BINDING/" + asset + "/" + id);
    return (ObjectValue) item;
  }
}
