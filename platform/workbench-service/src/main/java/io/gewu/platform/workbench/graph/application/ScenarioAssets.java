package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.Resource;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService.Issue;
import io.gewu.platform.workbench.graph.application.ScenarioForms.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 只在一次请求内持有授权目录。机组版本不替代点位修订，计量范围必须覆盖独立取得的全部成员。 */
record ScenarioAssets(Selection selection, String groupRevision, String bindingDigest, List<String> members,
                      List<Point> points, Resource calendar, List<FixedCalendar.Period> periods,
                      Map<String, ResourceSnapshot> resources, MultiRoleSnapshot sampling, List<Issue> issues,
                      Map<String, JsonNode> powerMembers) {
  record Point(String member, String role, String businessPointId, String deviceId, String fieldPath,
               String type, String unit, String bindingRevision, Stream stream, String acquisitionPointId) {}
  record Stream(String spaceId, String sourceInstanceId, String streamId, String streamRevision, String parserRevision) {}

  static ScenarioAssets load(GraphPointBindings bindings, String bearer, Identity space, Selection selection,
                             Duration budget) throws InterruptedException {
    var directory = bindings.assets(bearer, space);
    if (!space.value().equals(string(directory, "spaceId"))) throw new GraphException("ACCESS_DENIED", 403);
    var group = index(directory.path("groups"), "groupId").get(selection.groupId());
    if (group == null) throw new GraphException("GROUP_NOT_VISIBLE", 403);
    var revision = new Revision(string(group, "revision"));
    var members = new TreeSet<String>();
    var inputs = new ArrayList<Point>();
    var errors = new ArrayList<Issue>();
    var assets = index(directory.path("assets"), "assetId");
    var seen = new HashSet<String>();
    for (var item : group.path("members")) {
      var member = new Identity(item.asString("")).value();
      if (!members.add(member) || !assets.containsKey(member)) throw new GraphException("GROUP_SCOPE_INVALID", 422);
    }
    // 摘要按成员和角色稳定排序，目录分页或 JSON 对象键序不改变原授权对象。
    for (var member : members) {
      var points = index(assets.get(member).path("points"), "pointCode");
      for (var entry : new TreeMap<>(selection.roles()).entrySet()) {
        var role = entry.getKey();
        var point = points.get(entry.getValue());
        var path = "/members/" + member + "/points/" + role;
        if (point == null || !point.path("binding").isObject()) {
          errors.add(issue("POINT_MISSING", role, path));
          continue;
        }

        var binding = point.get("binding");
        var stream = decode(binding.path("stream").toString(), Stream.class);
        if (!space.value().equals(stream.spaceId())) throw new GraphException("ACCESS_DENIED", 403);
        new Identity(stream.sourceInstanceId());
        new Identity(stream.streamId());
        new Revision(stream.streamRevision());
        new Revision(stream.parserRevision());
        var source = new Point(member, role, string(point, "businessPointId"), string(binding, "deviceId"),
            string(binding, "fieldPath"), string(point, "type"), string(point, "unit"),
            string(binding, "bindingRevision"), stream, string(binding, "acquisitionPointId"));
        boolean numeric = selection.kind() == Kind.PRESSURE || selection.kind() == Kind.REALTIME
            ? source.type().equals("FLOAT64") : Set.of("FLOAT64", "INT32", "INT64").contains(source.type());
        if (!numeric || !source.unit().equals(selection.kind().units().get(role)))
          errors.add(issue("POINT_TYPE_OR_UNIT_MISMATCH", role, path));
        if (!seen.add(source.businessPointId())) errors.add(issue("DUPLICATE_POINT", role, path));
        inputs.add(source);
      }
    }
    if (members.isEmpty()) errors.add(issue("EMPTY_GROUP", null, "/members"));

    var digest = PreparedGraphSnapshot.digest(List.of(space.value(), selection.groupId(), revision.value(),
        write(members), write(inputs))).value();
    var resources = new HashMap<String, ResourceSnapshot>();
    Resource calendar = null;
    List<FixedCalendar.Period> periods = List.of();
    MultiRoleSnapshot snapshot = null;
    try {
      var reader = bindings.reader();
      if (selection.kind() == Kind.PRESSURE || selection.kind() == Kind.REALTIME) {
        snapshot = sampling(bindings, bearer, space, group, selection, budget);
        if (snapshot == null || !matches(snapshot, members, inputs))
          errors.add(issue("SAMPLING_SNAPSHOT_MISMATCH", null, "/selection/snapshotDigest"));
      }
      if (selection.kind() == Kind.METER) {
        var id = new Identity(selection.groupId());
        var index = authorized(reader.metering(bearer, space, id, null));
        if (!space.value().equals(string(index, "spaceId")) || !id.value().equals(string(index.path("target"), "id"))
            || !"GROUP".equals(string(index.path("target"), "kind"))) throw new GraphException("ACCESS_DENIED", 403);
        if (!string(directory, "directoryRevision").equals(string(index, "directoryRevision")))
          throw new GraphException("ASSET_DIRECTORY_CHANGED", 409);
        if (!index.hasNonNull("calendar")) errors.add(issue("CALENDAR_VERSION_MISSING", null, "/calendar"));
        else {
          calendar = decode(index.get("calendar").toString(), Resource.class);
          if (!space.value().equals(calendar.spaceId()) || calendar.origin() != WorkbenchMessages.Origin.ASSET_INHERITED)
            throw new GraphException("ACCESS_DENIED", 403);
          periods = metering(reader, bearer, space, id, selection, calendar, members, inputs, resources, errors);
        }
      }
    } catch (IOException unavailable) {
      throw new GraphException("ASSET_SERVICE_UNAVAILABLE", 503);
    } catch (GraphException rejected) {
      if (!Set.of("CALENDAR_VERSION_MISSING", "METERING_VERSION_MISSING", "CALENDAR_SOURCE_AMBIGUOUS")
          .contains(rejected.code())) throw rejected;
      errors.add(issue(rejected.code(), null, rejected.code().startsWith("CALENDAR") ? "/calendar" : "/selection/scopeId"));
    } catch (PointContractException invalid) {
      errors.add(issue(invalid.code(), null, "/metering" + invalid.pointer()));
    } catch (WireException invalid) {
      errors.add(issue(invalid.diagnostic().code(), null, "/metering" + invalid.diagnostic().location().jsonPointer()));
    }
    return new ScenarioAssets(selection, revision.value(), digest, List.copyOf(members), List.copyOf(inputs),
        calendar, periods, Map.copyOf(resources), snapshot, List.copyOf(errors),
        selection.kind() == Kind.POWER ? assets : Map.of());
  }

  private static MultiRoleSnapshot sampling(GraphPointBindings bindings, String bearer, Identity space,
      JsonNode group, Selection selection, Duration budget) throws IOException, InterruptedException {
    // 多角色冻结正文不写入单角色组目录。安装审批只补充精确引用，仍以当前身份核读正文并比对全部点。
    var refs = bindings.approved(space, selection.groupId(), selection.snapshotDigest());
    for (var row : group.path("snapshots")) {
      if (!string(row, "contentDigest").equals(selection.snapshotDigest())) continue;
      refs.add(new AssetBindingSnapshot.SnapshotRef(space, new Identity(selection.groupId()),
          new Revision(string(row, "revision")), new PackageDigest(selection.snapshotDigest())));
    }
    if (refs.size() != 1) return null;
    var ref = refs.iterator().next();
    var result = bindings.reader().read(bearer, ref, budget);
    if (result == null) throw new GraphException("ACCESS_DENIED", 403);
    return result instanceof MultiRoleSnapshot multi && multi.ref().equals(ref) ? multi : null;
  }

  /** 单角色窗口换键只能使用本次有权读取且与当前所有采集绑定一致的冻结正文。 */
  boolean matches(AssetBindingSnapshot snapshot) {
    var template = snapshot.template();
    if (!template.pointCode().value().equals(selection.roles().get(selection.kind() == Kind.METER ? "reading" : "temperature"))
        || snapshot.members().size() != members.size() || points.size() != members.size()) return false;
    for (var input : points) {
      var point = snapshot.bindings().get(new Identity(input.member()));
      if (point == null || !input.unit().equals(template.unit())
          || !input.type().equals(template.type().toString())
          || !matches(input, point, snapshot.stream().ref())) return false;
    }
    return true;
  }

  /** 选点摘要只含功率角色。来源快照还须逐成员核对同报其余角色，防止换源后借旧功率许可运行。 */
  boolean matchesPower(MultiRoleSnapshot snapshot) {
    var content = snapshot.content();
    var digest = selection.snapshotDigest();
    if (digest != null && !snapshot.ref().contentDigest().value().equals(digest)
        || !matches(snapshot, Set.copyOf(members), points)
        || !content.componentRoles().get(new Identity("power")).pointCode().value().equals(selection.roles().get("power")))
      return false;

    for (var member : members) {
      var current = index(powerMembers.get(member).path("points"), "pointCode");
      for (var entry : content.componentRoles().entrySet()) {
        var template = entry.getValue();
        var row = current.get(template.pointCode().value());
        if (row == null || !row.path("binding").isObject() || !string(row, "type").equals(template.type().toString())
            || !string(row, "unit").equals(template.unit())) return false;
        var binding = row.get("binding");
        var input = new Point(member, entry.getKey().value(), string(row, "businessPointId"), string(binding, "deviceId"),
            string(binding, "fieldPath"), string(row, "type"), string(row, "unit"), string(binding, "bindingRevision"),
            decode(binding.path("stream").toString(), Stream.class), string(binding, "acquisitionPointId"));
        var frozen = content.bindings().get(new Identity(member)).get(entry.getKey());
        if (!matches(input, frozen.point(), frozen.stream())) return false;
      }
    }
    return true;
  }

  private static boolean matches(MultiRoleSnapshot snapshot, Set<String> members, List<Point> points) {
    var content = snapshot.content();
    if (content.members().size() != members.size()) return false;
    for (var input : points) {
      var role = new Identity(input.role());
      var row = content.bindings().get(new Identity(input.member()));
      if (row == null || !row.containsKey(role)) return false;
      var binding = row.get(role);
      if (!matches(input, binding.point(), binding.stream())) return false;
    }
    return true;
  }

  private static boolean matches(Point input, AssetBindingSnapshot.Binding point, DataStreamContract.StreamRef stream) {
    return point.businessPointId().value().equals(input.businessPointId())
        && point.bindingRevision().value().equals(input.bindingRevision())
        && point.fieldPath().equals(input.fieldPath()) && point.deviceId().value().equals(input.deviceId())
        && point.acquisitionPointId().value().equals(input.acquisitionPointId())
        && stream.spaceId().value().equals(input.stream().spaceId())
        && stream.streamId().value().equals(input.stream().streamId())
        && stream.streamRevision().value().equals(input.stream().streamRevision())
        && stream.parserRevision().value().equals(input.stream().parserRevision())
        && stream.sourceInstanceId().value().equals(input.stream().sourceInstanceId());
  }

  private static List<FixedCalendar.Period> metering(GraphPointBindings.Reader reader, String bearer,
      Identity space, Identity group, Selection selection, Resource calendar, Set<String> members,
      List<Point> inputs, Map<String, ResourceSnapshot> resources, List<Issue> errors)
      throws IOException, InterruptedException {
    var scope = new AssetResourceRef(space, METERING_SCOPE, new Identity(selection.scopeId()),
        new Revision(selection.scopeVersion()));
    var ref = new AssetResourceRef(space, PRODUCTION_CALENDAR, new Identity(calendar.resourceId()),
        new Revision(calendar.publishedVersion()));
    if (ref.resourceId().equals(scope.resourceId())) throw new GraphException("RESOURCE_ID_CONFLICT", 422);
    var grant = new AssetResourceRef.ReadScope(space, Set.of(scope, ref));
    var codec = new MeteringResourceJsonCodec();
    var meters = codec.readScope(authorized(reader.metering(bearer, space, group, scope)).toString(), scope, grant);
    var days = codec.readCalendar(authorized(reader.metering(bearer, space, group, ref)).toString(), ref, grant);
    var selected = inputs.stream().map(p -> new Identity(p.businessPointId())).toList();
    var target = new HashSet<Identity>();
    members.forEach(m -> target.add(new Identity(m)));
    meters.requireAdditive(selected, target, days.startMillis(), days.expiresAtMillis());
    for (var point : meters.columns(selected, days.startMillis(), days.expiresAtMillis())) {
      if (!"kWh".equals(point.unit()) || point.direction() != MeteringScope.Direction.IMPORT
          || point.multiplierOwner() != MeteringScope.MultiplierOwner.SOURCE)
        errors.add(issue("METER_SCOPE_INCOMPATIBLE", "reading", "/metering/" + point.pointId().value()));
    }

    // 与区间汇总包共用已发布正文和完整分段。资源正文不受节点配置的 64 KiB 限制。
    var periods = days.periods();
    var segments = new ArrayList<String>();
    for (int i = 0; i < periods.size(); i += FixedCalendar.MAX_PERIODS) {
      var segment = new FixedCalendar(days.zoneId(), periods.subList(i, Math.min(periods.size(), i + FixedCalendar.MAX_PERIODS)));
      segments.add(codec.writeSegment(CalendarSegment.of(ref, new Identity("segment-" + i), segment)));
    }
    var document = "{\"published\":" + codec.writeCalendar(days) + ",\"segments\":[" + String.join(",", segments) + "]}";
    resources.put("scope", snapshot(scope.resourceId(), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        codec.writeScope(meters), "read"));
    resources.put("calendar", snapshot(ref.resourceId(), ResourceSnapshot.Kind.CALENDAR, document, "readCalendar"));
    return periods;
  }

  static ResourceSnapshot snapshot(Identity id, ResourceSnapshot.Kind kind, String document, String action) {
    return new ResourceSnapshot(id, kind, PackageDigest.ofBytes(document.getBytes(StandardCharsets.UTF_8)),
        (PublicValue.ObjectValue) value(read(document)), Set.of(action));
  }

  private static PublicValue value(JsonNode json) {
    if (json.isObject()) {
      var result = new TreeMap<String, PublicValue>();
      json.properties().forEach(entry -> result.put(entry.getKey(), value(entry.getValue())));
      return new PublicValue.ObjectValue(result);
    }
    if (json.isArray()) return new PublicValue.ListValue(json.valueStream().map(ScenarioAssets::value).toList());
    if (json.isBoolean()) return new PublicValue.BooleanValue(json.booleanValue());
    if (json.isNumber()) return new PublicValue.DecimalValue(json.decimalValue());
    if (json.isString()) return new PublicValue.TextValue(json.stringValue());
    throw new GraphException("ASSET_RESOURCE_INVALID", 502);
  }

  private static JsonNode authorized(JsonNode value) {
    if (value == null) throw new GraphException("ACCESS_DENIED", 403);
    return value;
  }

  private static Map<String, JsonNode> index(JsonNode rows, String key) {
    var result = new HashMap<String, JsonNode>();
    if (!rows.isArray()) throw new GraphException("ASSET_DIRECTORY_INVALID", 502);
    for (var row : rows) if (result.put(string(row, key), row) != null)
      throw new GraphException("ASSET_DIRECTORY_INVALID", 502);
    return result;
  }

  private static Issue issue(String code, String role, String field) {
    return new Issue(code, "ERROR", "points", null, role, field);
  }
}
