package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MeteringScope.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;

/** 消费宿主已授权的计量范围 v1 快照。节点按计量点分键，不展开覆盖对象，也不自行查找最新版本。 */
record MeterBinding(ResourceSnapshot snapshot, long start, long end, Map<Identity, Point> points) {
  enum Continuity { SOURCE_PAIR, DECLARED_NO_WRAP }

  static AssetResourceRef reference(ObjectValue config) {
    return new AssetResourceRef(new Identity(string(config, "spaceId")), AssetResourceRef.Kind.METERING_SCOPE,
        new Identity(string(config, "scopeId")), new Revision(string(config, "scopeVersion")));
  }

  static BigDecimal modulus(ObjectValue config) {
    var raw = string(config, "modulus");
    if ("NONE".equals(raw)) return null;
    if (!raw.matches("[0-9]{1,24}([.][0-9]{1,6})?")) throw new IllegalArgumentException("MODULUS_INVALID");
    var number = exact(new BigDecimal(raw));
    if (number.signum() <= 0) throw new IllegalArgumentException("MODULUS_INVALID");
    return number;
  }

  static void validate(ObjectValue config) {
    reference(config);
    modulus(config);
    Continuity.valueOf(string(config, "continuity"));
    MultiplierOwner.valueOf(string(config, "multiplierOwner"));
    if (Direction.valueOf(string(config, "direction")) == Direction.NET)
      throw new IllegalArgumentException("NET_METER_UNSUPPORTED");
  }

  static MeterBinding bind(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    var ref = reference(config);
    var snapshot = resources.get(ref.resourceId());
    if (snapshot == null || snapshot.kind() != ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        || !snapshot.resourceId().equals(ref.resourceId()) || !snapshot.permittedActions().contains("read"))
      throw new IllegalArgumentException("METER_SCOPE_UNAVAILABLE");

    var body = snapshot.description();
    var identity = (ObjectValue) body.values().get("ref");
    if (!(body.values().get("formatVersion") instanceof DecimalValue version)
        || version.value().compareTo(BigDecimal.ONE) != 0
        || !ref.kind().name().equals(string(identity, "kind"))
        || !ref.spaceId().value().equals(string(identity, "spaceId"))
        || !ref.resourceId().value().equals(string(identity, "resourceId"))
        || !ref.version().value().equals(string(identity, "version")))
      throw new IllegalArgumentException("METER_SCOPE_VERSION_MISMATCH");

    var points = ((ListValue) body.values().get("points")).values().stream()
        .map(raw -> point((ObjectValue) raw)).toList();
    var scope = new MeteringScope(ref, Long.parseLong(string(body, "startMillis")),
        Long.parseLong(string(body, "endMillis")), points);

    // 同一资源可以含多个方向或单位。仅接纳与本入口约定一致的计量点，其余键必须拒绝。
    var selected = new HashMap<Identity, Point>();
    for (var point : scope.points()) {
      if (point.direction().name().equals(string(config, "direction"))
          && point.unit().equals(string(config, "unit"))
          && point.multiplierOwner().name().equals(string(config, "multiplierOwner"))) {
        selected.put(point.pointId(), point);
      }
    }
    if (selected.isEmpty()) throw new IllegalArgumentException("METER_SCOPE_INCOMPATIBLE");
    return new MeterBinding(snapshot, scope.startMillis(), scope.endMillis(), Map.copyOf(selected));
  }

  private static Point point(ObjectValue raw) {
    var multiplier = new BigDecimal(string(raw, "multiplier"));
    if (multiplier.precision() > 30 || Math.abs((long) multiplier.scale()) > 30)
      throw new IllegalArgumentException("MULTIPLIER_PRECISION");
    return new Point(new Identity(string(raw, "pointId")), Direction.valueOf(string(raw, "direction")),
        string(raw, "unit"), MultiplierOwner.valueOf(string(raw, "multiplierOwner")), multiplier,
        ids(raw, "objects"), ((BooleanValue) raw.values().get("exhaustive")).value(), ids(raw, "includes"));
  }

  private static Set<Identity> ids(ObjectValue raw, String field) {
    var result = new HashSet<Identity>();
    for (var value : ((ListValue) raw.values().get(field)).values())
      if (!result.add(new Identity(((TextValue) value).value())))
        throw new IllegalArgumentException("DUPLICATE_METER_MEMBER");
    return result;
  }

  Point require(PublicValue key, long at) {
    var point = points.get(new Identity(((TextValue) key).value()));
    if (point == null || at < start || at >= end) throw new IllegalArgumentException("OUTSIDE_METER_SCOPE");
    return point;
  }
}
