package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.graph.application.ScenarioForms.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.json.WorkbenchMessages;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PowerSource;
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
                List<Issue> issues, Projection projection, ScenarioWindowSource.Approval source) {}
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
  private final Optional<ScenarioWindowSource> sources;

  ScenarioPlanning(GraphPointBindings bindings, HttpPackagePlanningClient packages,
                   GraphSemanticAnalyzer analyzer, Duration budget, Supplier<String> timeGrants,
                   Optional<ScenarioWindowSource> sources) {
    this.bindings = bindings;
    this.packages = packages;
    this.analyzer = analyzer;
    this.budget = budget;
    this.timeGrants = timeGrants;
    this.sources = sources;
  }

  Form form(String bearer, String space, JsonNode request, PreparedGraphSnapshot template) throws InterruptedException {
    var selection = decode(request.path("selection").toString(), Selection.class);
    var assets = ScenarioAssets.load(bindings, bearer, new Identity(space), selection, budget);
    var origin = source(bearer, new Identity(space), assets, null);
    HttpReceipt target = null;
    if (request.has("powerTarget"))
      target = PowerOutput.select(request.get("powerTarget"), assets, origin, bindings.directory(new Identity(space)));
    if (request.has("alarmTarget"))
      target = AlarmOutput.select(request.get("alarmTarget"), assets, origin, bindings.directory(new Identity(space)));
    return build(space, request, template, assets, origin, target);
  }

  private ScenarioWindowSource.Approval source(String bearer, Identity space, ScenarioAssets assets,
                                               Capture capture)
      throws InterruptedException {
    var kind = assets.selection().kind();
    if (!Set.of(Kind.WINDOW, Kind.ALARM, Kind.METER, Kind.POWER).contains(kind)
        || sources.isEmpty() || !assets.issues().isEmpty()) return null;
    var group = new Identity(assets.selection().groupId());
    var revision = new Revision(assets.groupRevision());
    var digest = new PackageDigest(assets.bindingDigest());
    var approval = (kind == Kind.POWER ? sources.get().power(bearer, space, group, revision, digest)
        : kind == Kind.METER ? sources.get().meter(bearer, space, group, revision, digest)
        : kind == Kind.ALARM ? sources.get().alarm(bearer, space, group, revision, digest)
        : sources.get().resolve(bearer, space, group, revision, digest)).orElse(null);
    if (approval == null) return null;

    var ref = approval.snapshot();
    if (!ref.spaceId().equals(space) || !ref.groupId().equals(group)) throw new GraphException("ACCESS_DENIED", 403);
    try {
      var snapshot = bindings.reader().read(bearer, ref, budget);
      if (snapshot == null) throw new GraphException("ACCESS_DENIED", 403);
      if (!ref.equals(snapshot.ref())) throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
      if (kind == Kind.POWER) {
        if (!(snapshot instanceof MultiRoleSnapshot multi) || approval.power() == null)
          throw new GraphException("POWER_SOURCE_MISMATCH", 409);
        try {
          if (!new PowerSource(multi, approval.power().evidence()).connector().equals(approval.connector())
              || !assets.matchesPower(multi))
            throw new GraphException("POWER_SOURCE_MISMATCH", 409);
        } catch (IllegalArgumentException changed) {
          throw new GraphException("POWER_SOURCE_MISMATCH", 409);
        }
      } else if (!(snapshot instanceof AssetBindingSnapshot single) || !assets.matches(single))
        throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
      if (capture != null) capture.snapshot = snapshot;
      return approval;
    } catch (java.io.IOException unavailable) {
      throw new GraphException("ASSET_SERVICE_UNAVAILABLE", 503);
    }
  }

  static final class Capture {
    BindingSnapshot snapshot;
    final Map<String, HttpPackagePlanningClient.Receipt> receipts = new java.util.concurrent.ConcurrentHashMap<>();
  }

  Result inspect(String bearer, Identity space, DraftInput input, Scope scope) throws InterruptedException {
    return inspect(bearer, space, input, scope, null);
  }

  Result inspect(String bearer, Identity space, DraftInput input, Scope scope, Capture capture)
      throws InterruptedException {
    return inspect(bearer, space, input, scope, capture, null);
  }

  Result inspect(String bearer, Identity space, DraftInput input, Scope scope, Capture capture, PackageDigest revision)
      throws InterruptedException {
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
      if (kind == Kind.POWER && !PowerOutput.approved(input, scope, assets, directory))
        issues.add(error("POWER_TARGET_UNAPPROVED", "integral", "/targets"));
      if (input.alarmDelivery() != null && !AlarmOutput.approved(input.alarmDelivery(), assets, directory))
        issues.add(error("ALARM_TARGET_UNAPPROVED", "sustained-alarm", "/alarmDelivery"));
    }

    var contexts = new HashMap<Identity, Context>();
    var configs = new HashMap<String, JsonNode>();
    var expected = new LinkedHashMap<String, String>();
    for (var row : pattern(kind)) expected.put(string(row, "nodeId"), string(row, "operatorType"));
    // 无来源的旧草稿不在预览时偷偷换图。带来源的草稿必须每次重新核对精确包及公开配置。
    boolean attached = Set.of(Kind.WINDOW, Kind.ALARM, Kind.METER, Kind.POWER).contains(kind)
        && input.graph().nodes().stream().anyMatch(n -> n.nodeId().equals("source"));
    var source = attached ? source(bearer, space, assets, capture) : null;
    for (var node : input.graph().nodes()) {
      var id = node.nodeId();
      if (attached && id.equals("source")) {
        if (source == null || !source.matches(node))
          issues.add(error("SCENARIO_TRIAL_SOURCE_MISMATCH", id, "/nodes/source"));
        contexts.put(new Identity(id), new Context(new Revision(assets.groupRevision()), Map.of()));
        continue;
      }
      var type = node.packageBinding().operatorType();
      if (!type.equals(expected.remove(id))) {
        issues.add(error("SCENARIO_OPERATOR_MISMATCH", id, "/operatorType"));
        continue;
      }
      var config = read(node.configJson());
      if (kind == Kind.POWER && source != null) {
        if (!source.power().integral().equals(node.packageBinding()))
          issues.add(error("POWER_PACKAGE_MISMATCH", id, "/packageDigest"));
        // 显式核验原图，不能由包服务补默认或在发布时替换半小时参数。
        if (!number(config, "periodMillis", 60000) || !number(config, "offsetMillis", 0)
            || !number(config, "validForMillis", source.power().validForMillis()))
          issues.add(error("POWER_MINUTE_REQUIRED", id, "/periodMillis"));
      }
      configs.put(id, config);
      contexts.put(new Identity(id), context(assets, node, config, space, issues, source));
    }
    expected.keySet().forEach(id -> issues.add(error("SCENARIO_NODE_MISSING", id, "/nodes")));
    checkEdges(input, kind, issues, attached);
    checkParameters(kind, configs, issues);

    // 未核对的资源不能传给插件。正常断线仍执行配置发现，允许原保存协议留下待修草稿。
    boolean unsafe = issues.stream().anyMatch(i -> !Set.of("SCENARIO_NODE_MISSING", "SCENARIO_EDGE_MISSING",
        "SCENARIO_EDGE_MISMATCH", "WINDOW_MISMATCH", "SCENARIO_PARAMETER_MISMATCH").contains(i.code()));
    if (unsafe) return result(scope, assets, issues, new GraphSemanticAnalyzer.Result(
        input.graph(), Map.of(), Map.of(), Map.of(), List.of()), Map.of(), Map.of(), List.of(), null, null);

    var remaining = Duration.ofNanos(deadline - System.nanoTime());
    if (remaining.toMillis() < 500) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    var boundary = !attached && expected.isEmpty()
        ? ScenarioInputs.boundary(kind, configs) : Map.<String, EventContract>of();
    var planner = revision != null ? packages.sampling(bearer, space, contexts, remaining, revision, null)
        : capture == null ? packages.bind(bearer, space, contexts, remaining)
        : packages.capture(bearer, space, contexts, remaining, capture.receipts);
    var resolved = analyzer.analyze(input.graph(), planner, Map.of(), boundary);
    if (input.alarmDelivery() != null) {
      var alarm = resolved.nodes().get("sustained-alarm");
      if (alarm == null || !io.gewu.platform.plan.AlarmPlan.deliveryContract().equals(alarm.outputContracts().get("out")))
        issues.add(error("ALARM_DELIVERY_CONTRACT_MISMATCH", "sustained-alarm", "/alarmDelivery"));
    }
    for (var issue : resolved.issues()) {
      // 末端由业务人员在输出页选择目标。此处只检查预览链，绝不签发丢弃或发布许可。
      if ("OUTPUT_CARDINALITY".equals(issue.code()) && (attached
          ? terminalNodes(kind).contains(issue.nodeId()) && "out".equals(issue.portId())
          : edges(kind).stream().noneMatch(e -> e.from().nodeId().equals(issue.nodeId())))) continue;
      var detail = issue.detail();
      var path = issue.fieldPath();
      if (path == null && detail != null && detail.location() != null) path = detail.location().jsonPointer();
      issues.add(new Issue(issue.code(), detail == null ? "ERROR" : detail.severity().name(),
          issue.nodeId(), issue.edgeId(), issue.portId(), path));
    }

    var grant = timeGrant(space, assets.bindingDigest());
    if ((kind == Kind.ALARM || kind == Kind.METER || kind == Kind.POWER) && attached
        && grant.progress() != RuntimeWindow.ProgressSource.VERIFIED_MARKER)
      issues.add(error("TRUSTED_PROGRESS_REQUIRED", "source", "/policy"));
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
    if (source != null) material.add(write(source));
    resolved.discovered().forEach((id, proof) -> material.add(write(List.of(id, proof.canonicalConfigJson(),
        proof.validationAttempt().value(), proof.resourceContextFingerprint().value()))));
    var digest = PreparedGraphSnapshot.digest(material).value();
    if (issues.stream().noneMatch(i -> "ERROR".equals(i.severity()))) {
      if (kind == Kind.WINDOW) {
        issues.add(attached
            ? new Issue("SCENARIO_TRIAL_PARTITIONS_REQUIRED", "WARNING", "equal", null, "in", "/trial/partitions")
            : new Issue("SCENARIO_TRIAL_SOURCE_REQUIRED", "WARNING", "window", null, "in", "/nodes/source"));
      } else if (kind == Kind.ALARM && !attached) {
        issues.add(new Issue("SCENARIO_TRIAL_CHAIN_UNSUPPORTED", "WARNING", "mapping", null, "in", "/nodes/mapping"));
      }
    }
    return result(scope, assets, issues, resolved, contexts, clocks, List.copyOf(caps), digest, source);
  }

  private static Result result(Scope scope, ScenarioAssets assets, List<Issue> issues,
      GraphSemanticAnalyzer.Result resolved, Map<Identity, Context> contexts, Map<String, String> clocks,
      List<String> caps, String digest, ScenarioWindowSource.Approval source) {
    boolean blocked = issues.stream().anyMatch(issue -> "ERROR".equals(issue.severity()));
    var projection = new Projection(scope.selection().kind(), scope.editSequence(), scope.selection().groupId(),
        assets.groupRevision(), assets.bindingDigest(), assets.members(), assets.points(), assets.calendar(),
        assets.periods(), caps, clocks, scope.targets(), blocked ? "BLOCKED" : "PRECHECKED", blocked ? null : digest);
    return new Result(resolved, contexts, List.copyOf(issues), projection, source);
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
                                 Identity space, List<Issue> issues, ScenarioWindowSource.Approval source) {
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
      var description = new TreeMap<String, PublicValue>();
      members.forEach((id, value) -> description.put(id, new PublicValue.Int32Value(value)));
      var value = new PublicValue.ObjectValue(Map.of("members", new PublicValue.ObjectValue(description),
          "group", new PublicValue.TextValue(assets.selection().groupId())));
      resources.put(relation, source == null ? ScenarioAssets.snapshot(relation, ResourceSnapshot.Kind.RELATION,
          write(Map.of("members", members, "group", assets.selection().groupId())), "readMembers")
          : new ResourceSnapshot(relation, ResourceSnapshot.Kind.RELATION, source.snapshot().contentDigest(),
              value, Set.of("readMembers")));
    }
    if (assets.selection().kind() == Kind.METER && !"source".equals(node.nodeId())) {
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

  private static void checkEdges(DraftInput input, Kind kind, List<Issue> issues, boolean attached) {
    var required = new LinkedHashMap<LogicalGraph.Endpoint, LogicalGraph.Endpoint>();
    if (attached) required.put(sourceEdge(kind).to(), sourceEdge(kind).from());
    for (var edge : edges(kind)) required.put(edge.to(), edge.from());
    for (var edge : input.graph().edges()) {
      if (!edge.from().equals(required.remove(edge.to())))
        issues.add(new Issue("SCENARIO_EDGE_MISMATCH", "ERROR", edge.to().nodeId(), edge.edgeId(),
            edge.to().portId(), "/edges/" + edge.edgeId() + "/from"));
    }
    required.forEach((to, from) -> issues.add(new Issue("SCENARIO_EDGE_MISSING", "ERROR",
        to.nodeId(), null, to.portId(), "/ports/" + to.portId())));
    // 精确终点与编辑目标已由 GraphDocuments 成对读取，目录授权由本次 inspect 另行核对。
    if (attached && kind == Kind.POWER && input.terminals().size() == 1
        && input.terminals().get(0).mode() == TerminalMode.HTTP_RECEIPT) return;
    var terminals = attached ? terminalNodes(kind).stream().map(name -> new TerminalSpec(
        new PortRef(new Identity(name), new Identity("out")), TerminalMode.DISCARD_AUDITED)).toList()
        : List.<TerminalSpec>of();
    if (terminals.size() != input.terminals().size() || !Set.copyOf(terminals).equals(Set.copyOf(input.terminals())))
      issues.add(error("SCENARIO_TERMINAL_INVALID", "outputs", "/terminals"));
  }

  private static boolean number(JsonNode config, String key, long expected) {
    var value = config.path(key);
    return value.isNumber() && value.decimalValue().compareTo(java.math.BigDecimal.valueOf(expected)) == 0;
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
