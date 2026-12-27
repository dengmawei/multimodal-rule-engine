package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.graph.application.ScenarioForms.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.json.WorkbenchMessages;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService.*;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** 场景编辑预检。仅对当前授权范围和包服务解析结果作结论，不生成来源、写权或可部署计划。 */
public final class ScenarioPlanning {
  public record Projection(Kind kind, long editSequence, String groupId, String groupRevision,
      String bindingDigest, List<String> members, List<ScenarioAssets.Point> points,
      WorkbenchMessages.Resource calendar, List<FixedCalendar.Period> periods,
      List<String> capabilities, Map<String, String> clocks, List<Target> targets,
      String status, String fingerprint) {}
  record Result(GraphSemanticAnalyzer.Result semantic, Map<Identity, Context> contexts,
                List<Issue> issues, Projection projection) {}
  record TimeGrant(String spaceId, String bindingDigest, RuntimeWindow.ProgressSource progress,
                   boolean reliableCutoff, List<String> capabilities) {
    TimeGrant {
      new Identity(spaceId);
      new PackageDigest(bindingDigest);
      Objects.requireNonNull(progress);
      capabilities = capabilities.stream().distinct().sorted().toList();
    }
  }

  private final GraphPointBindings bindings;
  private final HttpPackagePlanningClient packages;
  private final GraphSemanticAnalyzer analyzer;
  private final Duration budget;
  private final Supplier<String> timeGrants;

  ScenarioPlanning(GraphPointBindings bindings, HttpPackagePlanningClient packages,
                   GraphSemanticAnalyzer analyzer, Duration budget, Supplier<String> timeGrants) {
    this.bindings = bindings;
    this.packages = packages;
    this.analyzer = analyzer;
    this.budget = budget;
    this.timeGrants = timeGrants;
  }

  Form form(String bearer, String space, JsonNode request, PreparedGraphSnapshot template) throws InterruptedException {
    var selection = decode(request.path("selection").toString(), Selection.class);
    var assets = ScenarioAssets.load(bindings, bearer, new Identity(space), selection, budget);
    return build(space, request, template, assets);
  }

  Result inspect(String bearer, Identity space, DraftInput input, Scope scope) throws InterruptedException {
    long deadline = System.nanoTime() + budget.toNanos();
    var assets = ScenarioAssets.load(bindings, bearer, space, scope.selection(), budget);
    var issues = new ArrayList<>(assets.issues());
    var kind = scope.selection().kind();
    if (!scope.groupRevision().equals(assets.groupRevision()) || !scope.bindingDigest().equals(assets.bindingDigest()))
      issues.add(error("GROUP_BINDINGS_CHANGED", "points", "/selection/groupId"));
    if (!Objects.equals(scope.calendar(), assets.calendar()))
      issues.add(error("CALENDAR_VERSION_CHANGED", "shift", "/calendar"));
    if (!scope.targets().isEmpty()) {
      var directory = bindings.directory(space);
      var unique = new HashSet<String>();
      for (var target : scope.targets()) {
        var row = directory.get(target.id());
        if (row == null || !unique.add(target.id()) || !string(row, "bindingRevision").equals(target.bindingRevision())
            || !scope.selection().groupId().equals(string(row, "objectId")))
          issues.add(error("TARGET_SCOPE_DENIED", "outputs", "/targets/" + new Identity(target.id()).value()));
      }
    }

    var contexts = new HashMap<Identity, Context>();
    var configs = new HashMap<String, JsonNode>();
    var expected = new LinkedHashMap<String, String>();
    for (var row : pattern(kind)) expected.put(string(row, "nodeId"), string(row, "operatorType"));
    for (var node : input.graph().nodes()) {
      var id = node.nodeId();
      var type = node.packageBinding().operatorType();
      if (!type.equals(expected.remove(id))) {
        issues.add(error("SCENARIO_OPERATOR_MISMATCH", id, "/operatorType"));
        continue;
      }
      var config = read(node.configJson());
      configs.put(id, config);
      contexts.put(new Identity(id), context(assets, node, config, space, issues));
    }
    expected.keySet().forEach(id -> issues.add(error("SCENARIO_NODE_MISSING", id, "/nodes")));
    checkEdges(input, kind, issues);
    checkParameters(kind, configs, issues);

    // 未核对的资源不能传给插件。正常断线仍执行配置发现，允许原保存协议留下待修草稿。
    boolean unsafe = issues.stream().anyMatch(i -> !Set.of("SCENARIO_NODE_MISSING", "SCENARIO_EDGE_MISSING",
        "SCENARIO_EDGE_MISMATCH", "WINDOW_MISMATCH", "SCENARIO_PARAMETER_MISMATCH").contains(i.code()));
    if (unsafe) return result(scope, assets, issues, new GraphSemanticAnalyzer.Result(
        input.graph(), Map.of(), Map.of(), Map.of(), List.of()), Map.of(), Map.of(), List.of(), null);

    var remaining = Duration.ofNanos(deadline - System.nanoTime());
    if (remaining.toMillis() < 500) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    var boundary = expected.isEmpty() ? ScenarioInputs.boundary(kind, configs) : Map.<String, EventContract>of();
    var resolved = analyzer.analyze(input.graph(), packages.bind(bearer, space, contexts, remaining), Map.of(), boundary);
    for (var issue : resolved.issues()) {
      // 末端由业务人员在输出页选择目标。此处只检查预览链，绝不签发丢弃或发布许可。
      if ("OUTPUT_CARDINALITY".equals(issue.code()) && edges(kind).stream()
          .noneMatch(e -> e.from().nodeId().equals(issue.nodeId()))) continue;
      var detail = issue.detail();
      var path = issue.fieldPath();
      if (path == null && detail != null && detail.location() != null) path = detail.location().jsonPointer();
      issues.add(new Issue(issue.code(), detail == null ? "ERROR" : detail.severity().name(),
          issue.nodeId(), issue.edgeId(), issue.portId(), path));
    }

    var grant = timeGrant(space, assets.bindingDigest());
    var clocks = new TreeMap<String, String>();
    var caps = new TreeSet<String>();
    resolved.nodes().forEach((id, node) -> {
      caps.addAll(node.requiredCapabilities());
      if (ManagedProfile.requested(node)) {
        ManagedProfile profile;
        try {
          profile = ManagedProfile.require(node, node.requiredCapabilities());
        } catch (IllegalArgumentException mismatch) {
          issues.add(error(mismatch.getMessage(), id, "/requiredCapabilities"));
          return;
        }
        clocks.put(id, profile.clocks().name());
        if (profile.supports(RuntimeWindow.Domain.EVENT_TIME) && grant.progress() == RuntimeWindow.ProgressSource.NONE)
          issues.add(error("TRUSTED_PROGRESS_REQUIRED", id, "/policy"));
        if (profile.supports(RuntimeWindow.Domain.RUNTIME_CLOCK) && !grant.reliableCutoff())
          issues.add(error("RELIABLE_CUTOFF_REQUIRED", id, "/policy"));
        if (!grant.capabilities().containsAll(node.requiredCapabilities()))
          issues.add(error("MANAGED_COMBINATION_MISSING", id, "/requiredCapabilities"));
      }
    });
    var material = new ArrayList<>(List.of(space.value(), input.graphJson(), write(scope), write(grant)));
    resolved.discovered().forEach((id, proof) -> material.add(write(List.of(id, proof.canonicalConfigJson(),
        proof.validationAttempt().value(), proof.resourceContextFingerprint().value()))));
    var digest = PreparedGraphSnapshot.digest(material).value();
    return result(scope, assets, issues, resolved, contexts, clocks, List.copyOf(caps), digest);
  }

  private static Result result(Scope scope, ScenarioAssets assets, List<Issue> issues,
      GraphSemanticAnalyzer.Result resolved, Map<Identity, Context> contexts, Map<String, String> clocks,
      List<String> caps, String digest) {
    boolean blocked = issues.stream().anyMatch(issue -> "ERROR".equals(issue.severity()));
    var projection = new Projection(scope.selection().kind(), scope.editSequence(), scope.selection().groupId(),
        assets.groupRevision(), assets.bindingDigest(), assets.members(), assets.points(), assets.calendar(),
        assets.periods(), caps, clocks, scope.targets(), blocked ? "BLOCKED" : "PRECHECKED", blocked ? null : digest);
    return new Result(resolved, contexts, List.copyOf(issues), projection);
  }

  private TimeGrant timeGrant(Identity space, String digest) {
    try {
      TimeGrant selected = null;
      for (var grant : decode(timeGrants.get(), TimeGrant[].class)) {
        if (!space.value().equals(grant.spaceId()) || !digest.equals(grant.bindingDigest())) continue;
        if (selected != null) throw new IllegalArgumentException();
        selected = grant;
      }
      return selected != null ? selected
          : new TimeGrant(space.value(), digest, RuntimeWindow.ProgressSource.NONE, false, List.of());
    } catch (RuntimeException invalid) {
      throw new GraphException("SCENARIO_TIME_GRANTS_INVALID", 503);
    }
  }

  private static Context context(ScenarioAssets assets, LogicalGraph.Node node, JsonNode config,
                                 Identity space, List<Issue> issues) {
    var resources = new HashMap<Identity, ResourceSnapshot>();
    var type = node.packageBinding().operatorType();
    if (SamplingAssets.requiresSnapshot(type, node.configJson())) {
      var snapshot = SamplingAssets.project(type, node.configJson(), assets.sampling());
      if (snapshot == null) issues.add(error("SAMPLING_SNAPSHOT_REQUIRED", node.nodeId(), "/snapshot"));
      else resources.put(snapshot.resourceId(), snapshot);
    }
    if (type.equals("gewu.industrial.same-window")) {
      var members = new TreeMap<String, Integer>();
      assets.members().forEach(id -> members.put(id, 1));
      var relation = new Identity("unit-members");
      if (!relation.value().equals(config.path("relation").asString("")))
        issues.add(error("RELATION_MISMATCH", node.nodeId(), "/relation"));
      resources.put(relation, ScenarioAssets.snapshot(relation, ResourceSnapshot.Kind.RELATION,
          write(Map.of("members", members, "group", assets.selection().groupId())), "readMembers"));
    }
    if (assets.selection().kind() == Kind.METER) {
      var selection = assets.selection();
      boolean report = !node.nodeId().equals("delta");
      if (!space.value().equals(config.path("spaceId").asString(""))
          || !selection.scopeId().equals(config.path("scopeId").asString(""))
          || !selection.scopeVersion().equals(config.path("scopeVersion").asString("")))
        issues.add(error("METER_SCOPE_MISMATCH", node.nodeId(), "/scopeId"));
      if (report && assets.calendar() != null
          && (!assets.calendar().resourceId().equals(config.path("calendarId").asString(""))
          || !assets.calendar().publishedVersion().equals(config.path("calendarVersion").asString(""))))
        issues.add(error("CALENDAR_VERSION_MISMATCH", node.nodeId(), "/calendarVersion"));
      assets.resources().forEach((id, resource) -> {
        if (report || id.equals("scope")) resources.put(resource.resourceId(), resource);
      });
    }
    return new Context(new Revision(assets.groupRevision()), resources);
  }

  private static void checkEdges(DraftInput input, Kind kind, List<Issue> issues) {
    var required = new LinkedHashMap<LogicalGraph.Endpoint, LogicalGraph.Endpoint>();
    for (var edge : edges(kind)) required.put(edge.to(), edge.from());
    for (var edge : input.graph().edges()) {
      if (!edge.from().equals(required.remove(edge.to())))
        issues.add(new Issue("SCENARIO_EDGE_MISMATCH", "ERROR", edge.to().nodeId(), edge.edgeId(),
            edge.to().portId(), "/edges/" + edge.edgeId() + "/from"));
    }
    required.forEach((to, from) -> issues.add(new Issue("SCENARIO_EDGE_MISSING", "ERROR",
        to.nodeId(), null, to.portId(), "/ports/" + to.portId())));
    if (!input.terminals().isEmpty()) issues.add(error("SCENARIO_TERMINAL_INVALID", "outputs", "/terminals"));
  }

  private static void checkParameters(Kind kind, Map<String, JsonNode> configs, List<Issue> issues) {
    if (kind == Kind.WINDOW && configs.containsKey("window") && configs.containsKey("equal")) {
      for (var field : List.of("window", "field", "policy", "observedFromMillis", "refreshMillis",
          "coveragePercent", "minimumSamples"))
        if (!configs.get("window").path(field).equals(configs.get("equal").path(field)))
          issues.add(error("WINDOW_MISMATCH", "equal", "/" + field));
    }
    if (kind == Kind.ALARM && configs.containsKey("mapping") && configs.containsKey("sustained-alarm")) {
      for (var field : List.of("definitionId", "definitionVersion", "ruleVersion", "policy"))
        if (!configs.get("mapping").path(field).equals(configs.get("sustained-alarm").path(field)))
          issues.add(error("SCENARIO_PARAMETER_MISMATCH", "mapping", "/" + field));
    }
    for (var row : pattern(kind)) {
      var id = string(row, "nodeId");
      if (!configs.containsKey(id)) continue;
      for (var field : List.of("field", "view", "unit", "direction", "multiplierOwner", "sourceNodeId"))
        if (row.path("config").has(field) && !row.path("config").path(field).equals(configs.get(id).path(field)))
          issues.add(error("SCENARIO_PARAMETER_MISMATCH", id, "/" + field));
    }
  }

  private static Issue error(String code, String node, String path) {
    return new Issue(code, "ERROR", node, null, null, path);
  }
}
