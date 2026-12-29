package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.HttpReceipt;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 目标由空间管理员在受控配置中显式授予。浏览器只能选择，不能声明权限、地址或凭据。 */
final class OutputTargets {
  static final String OPERATOR = "gewu.result.publish";
  private static final Set<String> KEYS = Set.of("id", "spaceId", "objectId", "bindingRevision",
      "kind", "fields", "acceptsMembers", "maxMembers", "maxBytes", "minIntervalMillis", "pointScope", "memberIds");

  private OutputTargets() {}

  static Map<String, JsonNode> read(String document, Identity space) {
    try {
      var rows = GraphDocuments.read(document);
      if (!rows.isArray() || rows.size() > 256) throw new IllegalArgumentException();
      var targets = new LinkedHashMap<String, JsonNode>();
      for (var row : rows) {
        if (!space.value().equals(required(row, "spaceId"))) continue;
        if (!KEYS.containsAll(row.propertyNames())) throw new IllegalArgumentException();
        var id = new Identity(required(row, "id")).value();
        new Identity(required(row, "objectId"));
        new Revision(required(row, "bindingRevision"));
        var kind = required(row, "kind");
        var fields = row.path("fields");
        if (!Set.of("POINT", "HTTP").contains(kind) || !fields.isObject() || fields.isEmpty()
            || fields.size() > 64 || ("POINT".equals(kind) && fields.size() != 1)
            || targets.putIfAbsent(id, row) != null) throw new IllegalArgumentException();

        for (var entry : fields.properties()) {
          new Identity(entry.getKey());
          var spec = entry.getValue();
          var type = required(spec, "type");
          if ("MEMBERS".equals(type) != spec.has("columns")) throw new IllegalArgumentException();
          if (!spec.has("columns")) validateScalar(type);
          if (!Set.of("type", "unit", "columns").containsAll(spec.propertyNames())
              || (spec.has("unit") && required(spec, "unit").isBlank())) throw new IllegalArgumentException();
          if (spec.has("columns")) {
            var columns = spec.path("columns");
            if (!"HTTP".equals(kind) || !columns.isArray() || columns.isEmpty() || columns.size() > 64)
              throw new IllegalArgumentException();
            var names = new HashSet<Identity>();
            for (var column : columns) {
              if (!names.add(new Identity(required(column, "name"))) || column.size() != 2)
                throw new IllegalArgumentException();
              validateScalar(required(column, "type"));
            }
          }
        }
        if (row.has("memberIds")) {
          var ids = row.path("memberIds");
          if (!ids.isArray() || ids.isEmpty() || ids.size() > 1000) throw new IllegalArgumentException();
          var members = new HashSet<Identity>();
          for (var member : ids)
            if (!member.isString() || !members.add(new Identity(member.asString()))) throw new IllegalArgumentException();
          if ("POINT".equals(kind)) {
            var assets = new HashSet<Identity>();
            for (var member : row.path("pointScope").path("members"))
              assets.add(new Identity(required(member, "assetId")));
            if (!assets.equals(members)) throw new IllegalArgumentException();
          }
        }
        if (row.has("pointScope")) {
          if (!"POINT".equals(kind)) throw new IllegalArgumentException();
          validateScope(row.path("pointScope"));
        }
        if (row.has("acceptsMembers") && !row.path("acceptsMembers").isBoolean()) throw new IllegalArgumentException();
        for (var limit : List.of("maxMembers", "maxBytes", "minIntervalMillis")) {
          if (row.has(limit) && (!row.path(limit).isIntegralNumber() || row.path(limit).asLong() <= 0))
            throw new IllegalArgumentException();
        }
      }
      return targets;
    } catch (RuntimeException invalid) {
      throw new GraphException("OUTPUT_DIRECTORY_INVALID", 503);
    }
  }

  // 目录只声明允许预览的对象映射。资产修订、实际来源与权限均须另查，不能在目录中授予。
  private static void validateScope(JsonNode scope) {
    new Identity(required(scope, "pointCode"));
    var members = scope.path("members");
    if (scope.size() != 2 || !members.isArray() || members.isEmpty() || members.size() > 1000)
      throw new IllegalArgumentException();
    var assets = new HashSet<Identity>();
    var points = new HashSet<Identity>();
    for (var member : members) {
      var inputs = member.path("inputs");
      if (member.size() != 3 || !assets.add(new Identity(required(member, "assetId")))
          || !points.add(new Identity(required(member, "businessPointId")))
          || !inputs.isArray() || inputs.isEmpty() || inputs.size() > 10000) throw new IllegalArgumentException();
      for (var input : inputs) {
        var key = input.path("point");
        new Identity(required(key, "assetId"));
        new Identity(required(key, "businessPointId"));
        new Identity(required(input, "role"));
        if (input.size() != 3 || key.size() != 2 ||
            !Set.of("VALUE", "TRIGGER", "STATE", "MEMBER", "VALIDITY", "REQUIRED").contains(required(input, "kind")))
          throw new IllegalArgumentException();
      }
    }
  }

  /** 只从服务端已授权目录重建，不采信原图自报的资源摘要。 */
  static HttpReceipt fullEvent(JsonNode row, String group, Collection<String> members, JsonNode fields) {
    if (row == null || !"HTTP".equals(string(row, "kind")) || !group.equals(string(row, "objectId"))
        || !fields.equals(row.get("fields")) || row.has("minIntervalMillis") || row.has("maxBytes")
        || row.has("maxMembers") || row.path("acceptsMembers").asBoolean(false))
      return null;
    if (row.has("memberIds")) {
      var selected = new HashSet<String>();
      row.path("memberIds").forEach(item -> selected.add(item.stringValue()));
      if (!selected.equals(Set.copyOf(members))) return null;
    }
    var id = string(row, "id");
    var version = string(row, "bindingRevision");
    var config = GraphDocuments.read(write(Map.of("target", id, "kind", "HTTP", "bindingRevision", version)));
    var resource = OutputTargets.resolve(Map.of(id, row), config);
    if (resource == null || !resource.permittedActions().equals(Set.of("result.publish"))) return null;
    return new HttpReceipt(resource.resourceId(), new Revision(version), resource.contentDigest());
  }

  private static void validateScalar(String type) {
    if (type.matches("DECIMAL:[1-9][0-9]{0,4}:(0|[1-9][0-9]{0,4})")) {
      var parts = type.split(":");
      new ValueType.DecimalType(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
    } else {
      ValueType.Primitive.valueOf(type);
    }
  }

  private static String required(JsonNode row, String key) {
    if (!row.path(key).isString()) throw new IllegalArgumentException();
    return row.path(key).asString();
  }

  /** 每次规划只投影当前节点的精确绑定。字段与权限来自目录，包仍要核对类型、单位和策略。 */
  static ResourceSnapshot resolve(Map<String, JsonNode> targets, JsonNode config) {
    if (!config.path("target").isString()) return null;
    var row = targets.get(config.path("target").asString());
    if (row == null || !row.path("bindingRevision").equals(config.path("bindingRevision"))
        || !row.path("kind").equals(config.path("kind"))) return null;

    var id = new Identity(required(row, "id"));
    var fields = new TreeMap<String, JsonNode>();
    row.properties().forEach(entry -> {
      if (!Set.of("id", "pointScope").contains(entry.getKey())) fields.put(entry.getKey(), entry.getValue());
    });
    var canonical = new ConfigurationJsonCodec().canonicalize(GraphDocuments.write(fields));
    // 范围影响冻结摘要，但不向输出包泄露其他成员的实际点。旧目录保持原摘要算法。
    var digest = row.has("pointScope")
        ? PlanningFingerprint.of("result-output-point-scope-v1", List.of(id, canonical.fingerprint(),
            GraphDocuments.write(row.path("pointScope"))))
        : PlanningFingerprint.of("result-output-target-v1", List.of(id, canonical.fingerprint()));
    var action = "POINT".equals(required(row, "kind")) ? "point.write" : "result.publish";
    return new ResourceSnapshot(id, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        digest, canonical.value(), Set.of(action));
  }
}
