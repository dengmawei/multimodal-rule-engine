package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 编辑器只持有选取意图与周期。按同一次授权目录核对成员、点和修订，不能据此发布或签发运行快照。 */
public record PressureScope(int bindingCount, List<Group> groups, List<Member> producers, List<String> excluded) {
  public record Group(String groupId, String revision, int denominator, int producerCount) {}
  public record Member(String assetId, String groupId, String inlet, String outlet, int seconds, String source) {}

  static PressureScope verify(JsonNode scope, Identity space, JsonNode directory) {
    if (!space.value().equals(directory.path("spaceId").asString(""))
        || !directory.path("groups").isArray() || !directory.path("assets").isArray())
      throw new GraphException("ASSET_DIRECTORY_INVALID", 502);

    var groups = index(directory.get("groups"), "groupId");
    var assets = index(directory.get("assets"), "assetId");
    var sources = index(scope.path("sources"), "id");
    var selected = index(scope.path("members"), "id");
    var excluded = ids(scope.path("excluded"));
    require(!sources.isEmpty() && !selected.isEmpty() && Collections.disjoint(selected.keySet(), excluded));

    var all = new HashSet<String>();
    var rows = new ArrayList<Member>();
    var counts = new ArrayList<Group>();
    var plans = new HashMap<String, Set<String>>();
    require(scope.path("split").isBoolean());
    boolean split = scope.get("split").booleanValue();
    var points = new HashSet<String>();
    for (var source : sources.values()) {
      String groupId = text(source, "id");
      var members = membership(groups, source);
      var period = source.path("seconds");
      require(period.isNull() || validPeriod(period));
      int start = rows.size();
      for (var id : members) {
        // 同泵跨组需要另外的展开语义，当前方案禁止重复生产或重复计入分母。
        require(all.add(id) && assets.containsKey(id));
        if (excluded.contains(id)) continue;

        var row = selected.get(id);
        require(row != null && groupId.equals(text(row, "groupId")));
        var member = verifyPair(space, assets.get(id), row, period);
        require(points.add(member.inlet()) && points.add(member.outlet()));
        rows.add(member);
        plans.computeIfAbsent(split ? groupId : "", ignored -> new TreeSet<>()).add(id);
      }
      counts.add(new Group(groupId, text(source, "revision"), members.size(), rows.size() - start));
    }
    require(rows.size() == selected.size() && all.containsAll(excluded));
    verifyPlans(scope, plans, groups);
    return new PressureScope(points.size(), List.copyOf(counts), List.copyOf(rows), List.copyOf(excluded));
  }

  private static void verifyPlans(JsonNode scope, Map<String, Set<String>> expected, Map<String, JsonNode> groups) {
    var plans = scope.path("plans");
    var confirmed = scope.path("productionGroups");
    require(plans.isArray() && confirmed.isArray() && plans.size() == expected.size()
        && (confirmed.isEmpty() || confirmed.size() == plans.size()));
    for (int i = 0; i < plans.size(); i++) {
      var plan = plans.get(i);
      String key = plan.path("source").isNull() ? "" : text(plan, "source");
      var members = ids(plan.path("members"));
      require(members.equals(expected.remove(key)));
      if (!confirmed.isEmpty()) require(members.equals(membership(groups, confirmed.get(i))));
    }
  }

  private static Set<String> membership(Map<String, JsonNode> groups, JsonNode ref) {
    var group = groups.get(text(ref, "id"));
    if (group == null || !text(group, "revision").equals(text(ref, "revision")))
      throw new GraphException("PRESSURE_SCOPE_CHANGED", 409);
    return ids(group.path("members"));
  }

  private static Member verifyPair(Identity space, JsonNode asset, JsonNode row, JsonNode period) {
    if (!text(asset, "revision").equals(text(row, "revision")))
      throw new GraphException("PRESSURE_SCOPE_CHANGED", 409);
    var points = index(asset.path("points"), "pointCode");
    for (String direct : List.of("dp", "delta"))
      require(!points.containsKey(direct) || !points.get(direct).hasNonNull("binding"));

    var refs = row.path("points");
    require(refs.isArray() && refs.size() == 2);
    var inlet = binding(space, points.get("inlet"), refs.get(0));
    var outlet = binding(space, points.get("outlet"), refs.get(1));
    require(text(inlet, "deviceId").equals(text(outlet, "deviceId"))
        && inlet.get("stream").equals(outlet.get("stream"))
        && !text(inlet, "fieldPath").equals(text(outlet, "fieldPath"))
        && !text(inlet, "acquisitionPointId").equals(text(outlet, "acquisitionPointId")));

    var source = text(row, "source");
    require(validPeriod(row.path("seconds")));
    int seconds = row.get("seconds").intValue();
    require(switch (source) {
      case "单泵覆盖" -> true;
      case "恢复默认" -> seconds == 15;
      case "方案默认" -> period.isNull() && seconds == 15;
      case "机组继承" -> !period.isNull() && seconds == period.intValue();
      default -> false;
    });
    return new Member(text(row, "id"), text(row, "groupId"),
        text(points.get("inlet"), "businessPointId"), text(points.get("outlet"), "businessPointId"), seconds, source);
  }

  private static boolean validPeriod(JsonNode value) {
    // 规范 JSON 可能把 20 写为 2E+1。
    return value.isNumber() && Set.of(15, 20, 30).contains(value.intValue())
        && value.decimalValue().compareTo(java.math.BigDecimal.valueOf(value.intValue())) == 0;
  }

  private static JsonNode binding(Identity space, JsonNode point, JsonNode ref) {
    require(point != null && "FLOAT64".equals(text(point, "type")) && "MPa".equals(text(point, "unit"))
        && ref.isArray() && ref.size() == 2);
    var binding = point.path("binding");
    if (!binding.isObject() || !text(point, "businessPointId").equals(ref.get(0).asString(""))
        || !text(binding, "bindingRevision").equals(ref.get(1).asString(""))
        || !space.value().equals(text(binding.path("stream"), "spaceId")))
      throw new GraphException("PRESSURE_SCOPE_CHANGED", 409);
    return binding;
  }

  private static Map<String, JsonNode> index(JsonNode rows, String key) {
    require(rows.isArray());
    var result = new TreeMap<String, JsonNode>();
    for (var row : rows) require(result.put(text(row, key), row) == null);
    return result;
  }

  private static Set<String> ids(JsonNode rows) {
    require(rows.isArray());
    var result = new TreeSet<String>();
    for (var value : rows) require(value.isString() && !value.stringValue().isBlank() && result.add(value.stringValue()));
    return result;
  }

  private static String text(JsonNode row, String key) {
    var value = row.path(key);
    require(value.isString() && !value.stringValue().isBlank());
    return value.stringValue();
  }

  private static void require(boolean condition) {
    if (!condition) throw new GraphException("PRESSURE_SCOPE_INVALID", 422);
  }
}
