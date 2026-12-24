package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.workbench.graph.domain.PreparedGraphSnapshot;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 编辑器只持有选取意图与周期。按同一次授权目录核对成员、点和修订，不能据此发布或签发运行快照。 */
public record PressureScope(int bindingCount, List<Group> groups, List<Member> producers, List<String> excluded) {
  public record Group(String groupId, String revision, int denominator, int producerCount) {}
  public record Member(String assetId, String groupId, String inlet, String outlet, int seconds, String source) {}

  public record Check(int total, int ready, Map<String, String> issues, JsonNode scope) {}
  public record Changes(List<String> added, List<String> removed, List<String> changed) {}

  /** 成员和绑定全部来自同一次授权目录。阻断项也计入分母，未明确排除时不生成可套用方案。 */
  static Check preflight(JsonNode intent, Identity space, JsonNode directory) {
    GraphDocuments.exact(intent, "sources", "split", "excluded", "overrides");
    require(intent.get("split").isBoolean());
    var sources = index(intent.get("sources"), "id");
    var overrides = index(intent.get("overrides"), "id");
    var excluded = ids(intent.get("excluded"));
    require(!sources.isEmpty());
    validateDirectory(space, directory);
    var groups = index(directory.get("groups"), "groupId");
    var assets = index(directory.get("assets"), "assetId");

    var all = new TreeSet<String>();
    var issues = new TreeMap<String, String>();
    var members = new ArrayList<Object>();
    var plans = new TreeMap<String, List<String>>();
    boolean split = intent.get("split").booleanValue();
    for (var source : sources.values()) {
      GraphDocuments.exact(source, "id", "revision", "seconds");
      String group = text(source, "id");
      var period = source.get("seconds");
      require(period.isNull() || validPeriod(period));
      for (String id : membership(groups, source)) {
        require(all.add(id) && assets.containsKey(id));
        var asset = assets.get(id);
        var pair = index(asset.path("points"), "pointCode");
        String issue = issue(pair);
        if (issue != null) issues.put(id, issue);
        if (excluded.contains(id) || issue != null) continue;

        var override = overrides.remove(id);
        if (override != null) GraphDocuments.exact(override, "id", "seconds");
        var value = override == null ? period : override.get("seconds");
        require(value.isNull() || validPeriod(value));
        String origin = override == null ? (value.isNull() ? "方案默认" : "机组继承")
            : (value.isNull() ? "恢复默认" : "单泵覆盖");
        var refs = List.of("inlet", "outlet").stream().map(pair::get)
            .map(p -> List.of(text(p, "businessPointId"), text(p.get("binding"), "bindingRevision"))).toList();
        members.add(Map.of("id", id, "groupId", group, "revision", text(asset, "revision"), "points", refs,
            "seconds", value.isNull() ? 15 : value.intValue(), "source", origin));
        plans.computeIfAbsent(split ? group : "", ignored -> new ArrayList<>()).add(id);
      }
    }
    require(all.containsAll(excluded) && overrides.isEmpty());
    int ready = all.size() - issues.size();
    if (members.isEmpty() || !excluded.containsAll(issues.keySet()))
      return new Check(all.size(), ready, issues, null);

    var rows = plans.entrySet().stream().map(entry -> {
      var row = new HashMap<String, Object>();
      row.put("source", split ? entry.getKey() : null);
      row.put("members", entry.getValue());
      return row;
    }).toList();
    var scope = GraphDocuments.read(GraphDocuments.write(Map.of("sources", intent.get("sources"),
        "split", split, "excluded", excluded, "members", members, "plans", rows, "productionGroups", List.of())));
    verify(scope, space, directory);
    return new Check(all.size(), ready, issues, scope);
  }

  private static String issue(Map<String, JsonNode> points) {
    for (String direct : List.of("dp", "delta"))
      if (points.containsKey(direct) && points.get(direct).hasNonNull("binding")) return "DIRECT_REPORT";
    var inlet = points.get("inlet");
    var outlet = points.get("outlet");
    if (inlet == null || outlet == null) return "POINT_ROLE_MISSING";
    for (var point : List.of(inlet, outlet))
      if (!"FLOAT64".equals(text(point, "type")) || !"MPa".equals(text(point, "unit"))) return "PRESSURE_TYPE_INVALID";
    var a = inlet.path("binding");
    var b = outlet.path("binding");
    if (!a.isObject()) return b.isObject() ? "INLET_MISSING" : "PAIR_MISSING";
    if (!b.isObject()) return "OUTLET_MISSING";
    if (!text(a, "deviceId").equals(text(b, "deviceId")) || !a.path("stream").equals(b.path("stream")))
      return "PAIR_SOURCE_MISMATCH";
    if (text(a, "fieldPath").equals(text(b, "fieldPath"))
        || text(a, "acquisitionPointId").equals(text(b, "acquisitionPointId"))) return "PAIR_DUPLICATE";
    return null;
  }

  /** 即便周期数值相同，来源、点修订或所属机组变更仍需重新核对。旧生产成员不能因漏传整组而消失。 */
  static Changes compare(JsonNode before, JsonNode after) {
    Map<String, JsonNode> previous = before == null ? Map.of() : index(before.path("members"), "id");
    Map<String, JsonNode> next = after == null ? Map.of() : index(after.path("members"), "id");
    var removed = previous.keySet().stream().filter(id -> !next.containsKey(id)).toList();
    var added = next.keySet().stream().filter(id -> !previous.containsKey(id)).toList();
    var changed = next.keySet().stream().filter(previous::containsKey)
        .filter(id -> !previous.get(id).equals(next.get(id))).toList();
    return new Changes(added, removed, changed);
  }

  static void confirmRemovals(JsonNode before, JsonNode after) {
    var removed = compare(before, after).removed();
    if (!removed.isEmpty() && (after == null || !ids(after.path("excluded")).containsAll(removed)))
      throw new GraphException("PRESSURE_REMOVAL_UNCONFIRMED", 409);
  }

  /** 子草稿仅投影选定组的编辑范围。原图节点、资源许可、执行计划和试算依据一律不复制。 */
  static PreparedGraphSnapshot initial(JsonNode scope, int index, Identity space, JsonNode directory, String title) {
    verify(scope, space, directory);
    var plan = scope.get("plans").get(index);
    var selected = scope;
    if (scope.get("split").booleanValue()) {
      String group = text(plan, "source");
      var source = index(scope.get("sources"), "id").get(group);
      var groupMembers = membership(index(directory.get("groups"), "groupId"), source);
      var excluded = ids(scope.get("excluded"));
      excluded.retainAll(groupMembers);
      var members = scope.get("members").valueStream().filter(m -> group.equals(text(m, "groupId"))).toList();
      var confirmed = scope.get("productionGroups");
      selected = GraphDocuments.read(GraphDocuments.write(Map.of("split", true, "sources", List.of(source),
          "plans", List.of(plan), "members", members, "excluded", excluded,
          "productionGroups", confirmed.isEmpty() ? List.of() : List.of(confirmed.get(index)))));
      verify(selected, space, directory);
      if (title.length() + group.length() <= 253) title += " · " + group;
    }
    var empty = PreparedGraphSnapshot.empty(title);
    var input = GraphDocuments.input("pressure", "0", title, empty.graphJson(),
        GraphDocuments.write(Map.of("pressureScope", selected)));
    return input.withAnalysis("PARTIAL", GraphDocuments.read(empty.analysisJson()));
  }

  private static void validateDirectory(Identity space, JsonNode directory) {
    if (!space.value().equals(directory.path("spaceId").asString(""))
        || !directory.path("groups").isArray() || !directory.path("assets").isArray())
      throw new GraphException("ASSET_DIRECTORY_INVALID", 502);
  }

  static PressureScope verify(JsonNode scope, Identity space, JsonNode directory) {
    validateDirectory(space, directory);
    require(scope.isObject() && scope.size() == 6);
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
      require(source.size() == 3);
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
      require(plan.size() == 2);
      String key = plan.path("source").isNull() ? "" : text(plan, "source");
      var members = ids(plan.path("members"));
      require(members.equals(expected.remove(key)));
      if (!confirmed.isEmpty()) require(confirmed.get(i).size() == 2
          && members.equals(membership(groups, confirmed.get(i))));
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
    require(row.size() == 6 && issue(points) == null);

    var refs = row.path("points");
    require(refs.isArray() && refs.size() == 2);
    binding(space, points.get("inlet"), refs.get(0));
    binding(space, points.get("outlet"), refs.get(1));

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

  private static void binding(Identity space, JsonNode point, JsonNode ref) {
    require(ref.isArray() && ref.size() == 2 && ref.get(0).isString() && ref.get(1).isString());
    var binding = point.path("binding");
    if (!binding.isObject() || !text(point, "businessPointId").equals(ref.get(0).asString(""))
        || !text(binding, "bindingRevision").equals(ref.get(1).asString(""))
        || !space.value().equals(text(binding.path("stream"), "spaceId")))
      throw new GraphException("PRESSURE_SCOPE_CHANGED", 409);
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
