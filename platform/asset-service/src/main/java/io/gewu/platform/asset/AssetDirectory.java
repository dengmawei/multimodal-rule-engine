package io.gewu.platform.asset;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.MultiRoleSnapshot.*;
import io.gewu.platform.json.WireException;
import java.util.*;
import java.util.function.Function;

/** 空间内的一致编辑视图。一次事务只修改本次读出的副本，快照正文与持有者不在目录内。 */
public record AssetDirectory(Map<String, Template> templates, Map<String, Asset> assets,
                             Map<String, Group> groups) {
  public enum Kind { TEMPLATE, ASSET, GROUP }

  public record Spec(String templatePointId, String name, String pointCode, String type, String unit) {
    public Spec {
      new Identity(templatePointId);
      validatePoint(name, pointCode, type, unit);
    }

    TemplatePoint contract() {
      return new TemplatePoint(new Identity(templatePointId), new Identity(pointCode),
          ValueType.Primitive.valueOf(type), unit);
    }
  }

  public record Template(String templateId, String name, String revision, List<Spec> points) {}
  public record Inherited(String templatePointId, String businessPointId) {}
  public record Extension(String businessPointId, String name, String pointCode, String type, String unit) {}
  public record Asset(String assetId, String name, String templateId, String revision, List<Point> points) {}
  public record Point(String businessPointId, String templatePointId, String name, String pointCode,
                      String type, String unit, Source binding) {
    Point bind(Source source) {
      return new Point(businessPointId, templatePointId, name, pointCode, type, unit, source);
    }
  }

  public record Origin(String spaceId, String streamId, String streamRevision,
                       String parserRevision, String sourceInstanceId) {
    StreamRef ref() {
      return new StreamRef(new Identity(spaceId), new Identity(sourceInstanceId), new Identity(streamId),
          new Revision(streamRevision), new Revision(parserRevision));
    }
  }

  public record Source(Origin stream, String acquisitionPointId, String deviceId,
                       String fieldPath, String bindingRevision) {
    Binding contract(String businessPoint) {
      return new Binding(new Identity(acquisitionPointId), new Identity(deviceId), fieldPath,
          new Identity(businessPoint), new Revision(bindingRevision));
    }
  }

  public record Reference(String spaceId, String groupId, String revision, String contentDigest) {
    static Reference of(SnapshotRef ref) {
      return new Reference(ref.spaceId().value(), ref.groupId().value(),
          ref.revision().value(), ref.contentDigest().value());
    }

    public SnapshotRef contract() {
      return new SnapshotRef(new Identity(spaceId), new Identity(groupId),
          new Revision(revision), new PackageDigest(contentDigest));
    }
  }

  public record Group(String groupId, String revision, List<String> members, List<Reference> snapshots) {
    Group advance() {
      return new Group(groupId, next(revision), members, snapshots);
    }
  }

  static AssetDirectory empty() {
    return new AssetDirectory(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
  }

  void createTemplate(String id, String expected, String name, List<Spec> points) {
    checkRevision(expected, templates.containsKey(id) ? templates.get(id).revision() : "0");
    require(!templates.containsKey(id) && !points.isEmpty(), "/id", "INVALID_TEMPLATE");
    var ids = new HashSet<String>();
    templates.values().forEach(t -> t.points().forEach(p -> ids.add(p.templatePointId())));
    var codes = new HashSet<String>();
    for (var point : points) {
      require(ids.add(point.templatePointId()) && codes.add(point.pointCode()), "/points", "DUPLICATE_POINT");
    }

    templates.put(id, new Template(id, label(name), "1", List.copyOf(points)));
  }

  /** 继承点的类型、单位与用途只能取自指定模板修订。调用方仅分配业务点身份。 */
  void createAsset(String id, String expected, String name, String templateId,
                   String templateRevision, List<Inherited> inherited) {
    checkRevision(expected, assets.containsKey(id) ? assets.get(id).revision() : "0");
    require(!assets.containsKey(id), "/id", "ASSET_EXISTS");
    var template = templates.get(templateId);
    require(template != null, "/templateId", "TEMPLATE_NOT_FOUND");
    checkRevision(templateRevision, template.revision());

    var mapping = new HashMap<String, String>();
    var used = businessIds();
    for (var entry : inherited) {
      var businessId = new Identity(entry.businessPointId()).value();
      require(mapping.put(entry.templatePointId(), businessId) == null && used.add(businessId),
          "/points", "DUPLICATE_POINT");
    }
    require(mapping.size() == template.points().size(), "/points", "POINT_SET_MISMATCH");
    var points = new ArrayList<Point>();
    for (var spec : template.points()) {
      String business = mapping.get(spec.templatePointId());
      require(business != null, "/points", "POINT_SET_MISMATCH");
      points.add(new Point(business, spec.templatePointId(), spec.name(), spec.pointCode(),
          spec.type(), spec.unit(), null));
    }

    assets.put(id, new Asset(id, label(name), templateId, "1", points));
  }

  private Set<String> businessIds() {
    var ids = new HashSet<String>();
    assets.values().forEach(asset -> asset.points().forEach(p -> ids.add(p.businessPointId())));
    return ids;
  }

  void extend(Asset asset, Extension point) {
    validatePoint(point.name(), point.pointCode(), point.type(), point.unit());
    new Identity(point.businessPointId());
    require(!businessIds().contains(point.businessPointId())
        && asset.points().stream().noneMatch(p -> p.pointCode().equals(point.pointCode())),
        "/point", "DUPLICATE_POINT");

    var points = new ArrayList<>(asset.points());
    points.add(new Point(point.businessPointId(), null, point.name(), point.pointCode(),
        point.type(), point.unit(), null));
    update(asset, points);
  }

  Asset asset(String id, String expected) {
    var asset = assets.get(id);
    require(asset != null, "/id", "ASSET_NOT_FOUND");
    checkRevision(expected, asset.revision());
    return asset;
  }

  void bind(Asset asset, String business, Origin origin, String acquisitionPointId,
            String deviceId, String fieldPath, DataStreamContract stream) {
    var points = new ArrayList<>(asset.points());
    var point = points.stream().filter(p -> p.businessPointId().equals(business)).findFirst()
        .orElseThrow(() -> failure("/businessPointId", "POINT_NOT_FOUND"));
    validateBinding(point, fieldPath, stream);

    String revision = point.binding() == null ? "1" : next(point.binding().bindingRevision());
    points.set(points.indexOf(point), point.bind(new Source(origin, acquisitionPointId, deviceId, fieldPath, revision)));
    update(asset, points);
  }

  static void validateBinding(Point point, String fieldPath, DataStreamContract stream) {
    var field = stream.fields().stream().filter(f -> f.fieldPath().equals(fieldPath)).findFirst()
        .orElseThrow(() -> failure("/fieldPath", "FIELD_MISMATCH"));
    require(field.pointCode().value().equals(point.pointCode())
        && (!Set.of("de", "nde").contains(point.pointCode()) || field.propertyName().equals(point.pointCode())),
        "/fieldPath", "FIELD_MISMATCH");
    require(field.type().equals(ValueType.Primitive.valueOf(point.type())), "/type", "TYPE_MISMATCH");
    require(field.unit().equals(point.unit()), "/unit", "UNIT_MISMATCH");
  }

  private void update(Asset asset, List<Point> points) {
    assets.put(asset.assetId(), new Asset(asset.assetId(), asset.name(), asset.templateId(),
        next(asset.revision()), points));
    // 成员换绑也会使机组的规划基准过时。未涉及的机组及所有已冻结引用保持原样。
    groups.replaceAll((id, group) -> group.members().contains(asset.assetId()) ? group.advance() : group);
  }

  void members(String id, String expected, List<String> members) {
    Group old = groups.get(id);
    checkRevision(expected, old == null ? "0" : old.revision());
    require(!members.isEmpty() && new HashSet<>(members).size() == members.size()
        && assets.keySet().containsAll(members), "/members", "INVALID_MEMBERS");

    groups.put(id, new Group(id, next(expected), List.copyOf(members),
        old == null ? List.of() : old.snapshots()));
  }

  Group group(String id, String expected) {
    Group group = groups.get(id);
    require(group != null, "/groupId", "GROUP_NOT_FOUND");
    checkRevision(expected, group.revision());
    return group;
  }

  record Selection(Spec spec, Origin origin, Map<Identity, Binding> bindings, List<String> missing) {}

  /** 从机组清单出发，保留没有目标点或尚未绑定的成员。不得以成功解析的设备数充当分母。 */
  Selection select(Group group, String templatePointId) {
    var spec = templates.values().stream().flatMap(t -> t.points().stream())
        .filter(p -> p.templatePointId().equals(templatePointId)).findFirst()
        .orElseThrow(() -> failure("/templatePointId", "POINT_NOT_FOUND"));
    var missing = new ArrayList<String>();
    var bindings = new LinkedHashMap<Identity, Binding>();
    var devices = new HashSet<String>();
    Origin origin = null;
    for (String member : group.members()) {
      var point = assets.get(member).points().stream()
          .filter(p -> templatePointId.equals(p.templatePointId())).findFirst().orElse(null);
      if (point == null || point.binding() == null) {
        missing.add(member);
        continue;
      }

      var source = point.binding();
      String path = "/bindings/" + member;
      require(origin == null || origin.equals(source.stream()), path + "/stream", "STREAM_MISMATCH");
      require(devices.add(source.deviceId()), path + "/deviceId", "DUPLICATE_BINDING");
      origin = source.stream();
      bindings.put(new Identity(member), source.contract(point.businessPointId()));
    }
    return new Selection(spec, origin, bindings, missing);
  }

  /** 受信资产侧提供本次选择的角色和静态属性，成员与业务点修订以锁定的目录为准。 */
  public record RoleSelection(Map<Identity, Identity> templateByRole,
                              Map<Identity, AttributeSpec> attributeSpecs,
                              Map<Identity, Member> members) {
    public RoleSelection {
      templateByRole = Map.copyOf(templateByRole);
      attributeSpecs = Map.copyOf(attributeSpecs);
      members = Map.copyOf(members);
    }
  }

  Content selectRoles(Group group, RoleSelection selection, Function<Origin, DataStreamContract> loadStream) {
    var requested = selection.members().keySet().stream().map(Identity::value).toList();
    require(new HashSet<>(group.members()).equals(new HashSet<>(requested)), "/members", "SCOPE_MISMATCH");

    var specs = new HashMap<Identity, TemplatePoint>();
    templates.values().forEach(t -> t.points().forEach(spec ->
        specs.put(new Identity(spec.templatePointId()), spec.contract())));
    var roles = new HashMap<Identity, TemplatePoint>();
    selection.templateByRole().forEach((role, template) -> {
      require(specs.containsKey(template), "/componentRoles/" + role.value(), "POINT_NOT_FOUND");
      roles.put(role, specs.get(template));
    });

    var streams = new HashMap<Origin, DataStreamContract>();
    var bindings = new HashMap<Identity, Map<Identity, RoleBinding>>();
    for (String member : group.members()) {
      var inherited = new HashMap<String, Point>();
      for (var point : assets.get(member).points()) {
        if (point.templatePointId() != null) inherited.put(point.templatePointId(), point);
      }

      var points = new HashMap<Identity, RoleBinding>();
      for (var entry : roles.entrySet()) {
        var point = inherited.get(entry.getValue().templatePointId().value());
        require(point != null && point.binding() != null,
            "/bindings/" + member + "/" + entry.getKey().value(), "BINDING_MISSING");

        var source = point.binding();
        var stream = streams.computeIfAbsent(source.stream(), loadStream);
        points.put(entry.getKey(), new RoleBinding(stream.ref(), source.contract(point.businessPointId())));
      }
      bindings.put(new Identity(member), points);
    }

    return new Content(Set.copyOf(streams.values()), roles, selection.attributeSpecs(),
        selection.members(), bindings);
  }

  static String next(String current) {
    return Long.toString(Math.incrementExact(Long.parseLong(current)));
  }

  static void checkRevision(String supplied, String actual) {
    if (!new Revision(supplied).value().equals(actual))
      throw new IllegalArgumentException("ASSET_REVISION_CONFLICT");
  }

  static String label(String text) {
    if (text == null || text.isBlank() || text.length() > 128 || text.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("INVALID_LABEL");
    return text;
  }

  static void validatePoint(String name, String code, String type, String unit) {
    label(name);
    new Identity(code);
    label(unit);
    require(Set.of("FLOAT64", "INT32", "INT64", "BOOLEAN", "STRING").contains(type),
        "/type", "UNSUPPORTED_POINT_TYPE");
  }

  static void require(boolean condition, String pointer, String code) {
    if (!condition) throw failure(pointer, code);
  }

  static WireException failure(String pointer, String code) {
    return new WireException(pointer, code, "asset definition rejected");
  }
}
