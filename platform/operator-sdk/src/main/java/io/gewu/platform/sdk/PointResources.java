package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;

/** 宿主完成快照正文验签、空间授权后投影给算子。禁止把图配置中的自报字段当作授权材料。 */
public final class PointResources {
  private PointResources() {}

  public static ResourceSnapshot relation(AssetBindingSnapshot snapshot, Set<String> permittedActions) {
    var ref = snapshot.ref();
    var stream = snapshot.stream().ref();
    var points = new TreeMap<String, PublicValue>();
    for (var asset : snapshot.members()) {
      var binding = snapshot.bindings().get(asset);
      points.put(asset.value(), new TextValue(binding.businessPointId().value()));
    }
    var template = snapshot.template();
    if (template.type() != ValueType.Primitive.FLOAT64 || !"℃".equals(template.unit()))
      throw new IllegalArgumentException("TEMPERATURE_FIELD_REQUIRED");
    var fields = new ObjectValue(Map.of(
        "spaceId", new TextValue(ref.spaceId().value()),
        "revision", new TextValue(ref.revision().value()),
        "sourceInstanceId", new TextValue(stream.sourceInstanceId().value()),
        "streamId", new TextValue(stream.streamId().value()),
        "streamRevision", new TextValue(stream.streamRevision().value()),
        "parserRevision", new TextValue(stream.parserRevision().value()),
        "fieldPath", new TextValue(snapshot.bindings().values().iterator().next().fieldPath()),
        "templatePointId", new TextValue(template.templatePointId().value()),
        "points", new ObjectValue(points)));
    return new ResourceSnapshot(ref.groupId(), ResourceSnapshot.Kind.RELATION, ref.contentDigest(), fields, permittedActions);
  }
}
