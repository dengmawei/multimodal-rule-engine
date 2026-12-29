package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.SamplingResources;
import io.gewu.platform.plan.SamplingAdmission;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.application.GraphDocuments.DraftInput;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 把当前编辑输入、权威图修订、规划结果与持久保存意图接在同一授权范围。 */
public final class GraphWorkbenchService {
  public record Created(String graphId,String requestId,String resultRevision) {}
  public record DraftView(String graphId,String revision,String title,String graphJson,String editorStateJson,
      JsonNode analysis,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      JsonNode templateSource) {}
  public record ContractBinding(String nodeId, String operatorType, String packageDigest, String catalogGeneration,
      List<Port> ports) {}
  public record ContractReport(String graphId, String revision, String snapshotDigest, String status,
      String planEvidence, String planFingerprint, List<ContractBinding> bindings, List<Issue> diagnostics) {}
  public record SaveView(String operationId,String saveId,String graphId,String expectedRevision,
      String phase,String reason,String waitingCode,String resultRevision,String analysisState) {}
  public record Preview(String graphId,String saveId,String revision,String inputFingerprint,Analysis analysis,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      ScenarioPlanning.Projection scenario) {}
  public record Issue(String code,String severity,String nodeId,String edgeId,String portId,String fieldPath) {}
  public record MemberColumn(String name, String type) {}
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  public record OutputSpec(String type, List<MemberColumn> columns) {}
  public record FieldChoice(String path, String type, String unit, String meaning, String kind,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      OutputSpec outputSpec) {}
  public record Port(String portId, String direction,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<FieldChoice> fields,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      PortGuidance guidance) {
    public Port(String portId, String direction) { this(portId, direction, null, null); }
    public Port(String portId, String direction, List<FieldChoice> fields) { this(portId, direction, fields, null); }
  }

  /** 上游字段仅来自本次解析成功的输出。联合事件保留分支名，避免把可选字段误作全量可用。 */
  private static List<FieldChoice> fields(EventContract contract) {
    if (contract == null) return null;
    var result = new ArrayList<FieldChoice>();
    contract.fields().forEach((path, field) -> result.add(choice(path, field, null)));
    if (contract.recordKindFields() != null) {
      contract.recordKindFields().forEach((kind, branch) ->
          branch.forEach((path, field) -> result.add(choice(path, field, kind))));
    }
    return List.copyOf(result);
  }

  private static FieldChoice choice(String path, EventContract.Field field, String kind) {
    var type = field.type();
    if (type instanceof ValueType.NullableType nullable) type = nullable.type();
    String label = type instanceof ValueType.Primitive primitive ? primitive.name()
        : type instanceof ValueType.DecimalType ? "DECIMAL"
        : type instanceof ValueType.ArrayType ? "ARRAY" : "OBJECT";
    return new FieldChoice(path, label, field.unit(), field.meaning(), kind, outputSpec(type));
  }

  // 旧表单仍读取简短类型。输出映射必须精确到小数位和成员列，不能按显示名称猜测。
  static OutputSpec outputSpec(ValueType type) {
    if (type instanceof ValueType.DecimalType) return new OutputSpec(scalarName(type), null);
    if (!(type instanceof ValueType.ArrayType array)
        || !(array.elementType() instanceof ValueType.ObjectType row)) return null;
    var columns = new ArrayList<MemberColumn>();
    for (var entry : new TreeMap<>(row.fields()).entrySet()) {
      var name = scalarName(entry.getValue().type());
      if (!entry.getValue().required() || name == null) return null;
      columns.add(new MemberColumn(entry.getKey(), name));
    }
    return new OutputSpec("MEMBERS", List.copyOf(columns));
  }

  private static String scalarName(ValueType type) {
    if (type instanceof ValueType.Primitive primitive) return primitive.name();
    if (type instanceof ValueType.DecimalType d) return "DECIMAL:" + d.precision() + ":" + d.scale();
    return null;
  }
  public record Node(String nodeId,String packageDigest,String catalogGeneration,String validationAttempt,
      String normalizedConfigJson,List<Port> ports) {}
  public record Stage(String stageId,List<String> nodeIds,String role,List<String> internalEdges,
      String keyDomain,List<String> keyFields,String timeProfile,String asyncMode) {}
  public record Exchange(String exchangeId,String edgeId,String fromStage,String toStage,String mode,String orderingProfile,
      String fromPort,String toPort,String contractId) {}
  public record Terminal(String nodeId,String portId,String mode) {}
  public record Plan(String graphFingerprint,String planningInputFingerprint,String planFingerprint,
      List<Stage> stages,List<Exchange> exchanges,List<Terminal> terminals,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      SamplingPlan.Description sampling) {}
  public record Analysis(String status,List<Issue> diagnostics,List<Node> nodes,Plan plan) {}
  private record Analyzed(Analysis view, ExecutionPlan plan,
      Map<String, GraphSemanticAnalyzer.Discovery> declarations, GraphPointBindings.Result prepared,
      ScenarioPlanning.Projection scenario) {}

  private final GraphDraftStore drafts;
  private final GraphSaveStore intents;
  private final GraphSaveCoordinator saves;
  private final HttpPackagePlanningClient packages;
  private final GraphSemanticAnalyzer semantic;
  private final StagePlanner planner;
  private final GraphPlanningProfile profile;
  private final Duration budget;
  private final GraphPointBindings points;
  private final ScenarioService scenarios;
  private final ScenarioPlanning forms;
  private final SamplingPublication publications;
  private final WindowPublication windows;

  public GraphWorkbenchService(GraphDraftStore drafts,GraphSaveStore intents,GraphSaveCoordinator saves,
      HttpPackagePlanningClient packages,GraphSemanticAnalyzer semantic,StagePlanner planner,
      GraphPlanningProfile profile,Duration budget,GraphPointBindings points, ScenarioService scenarios) {
    this(drafts, intents, saves, packages, semantic, planner, profile, budget, points, scenarios, () -> "[]");
  }

  public GraphWorkbenchService(GraphDraftStore drafts, GraphSaveStore intents, GraphSaveCoordinator saves,
      HttpPackagePlanningClient packages, GraphSemanticAnalyzer semantic, StagePlanner planner,
      GraphPlanningProfile profile, Duration budget, GraphPointBindings points, ScenarioService scenarios,
      java.util.function.Supplier<String> timeGrants) {
    this(drafts, intents, saves, packages, semantic, planner, profile, budget, points, scenarios, timeGrants,
        Optional.empty());
  }

  public GraphWorkbenchService(GraphDraftStore drafts, GraphSaveStore intents, GraphSaveCoordinator saves,
      HttpPackagePlanningClient packages, GraphSemanticAnalyzer semantic, StagePlanner planner,
      GraphPlanningProfile profile, Duration budget, GraphPointBindings points, ScenarioService scenarios,
      java.util.function.Supplier<String> timeGrants, Optional<ScenarioWindowSource> sources) {
    this(drafts, intents, saves, packages, semantic, planner, profile, budget, points, scenarios, timeGrants, sources, null);
  }

  public GraphWorkbenchService(GraphDraftStore drafts, GraphSaveStore intents, GraphSaveCoordinator saves,
      HttpPackagePlanningClient packages, GraphSemanticAnalyzer semantic, StagePlanner planner,
      GraphPlanningProfile profile, Duration budget, GraphPointBindings points, ScenarioService scenarios,
      java.util.function.Supplier<String> timeGrants, Optional<ScenarioWindowSource> sources,
      SamplingPublication publications) {
    this(drafts, intents, saves, packages, semantic, planner, profile, budget, points, scenarios,
        timeGrants, sources, publications, null);
  }

  public GraphWorkbenchService(GraphDraftStore drafts, GraphSaveStore intents, GraphSaveCoordinator saves,
      HttpPackagePlanningClient packages, GraphSemanticAnalyzer semantic, StagePlanner planner,
      GraphPlanningProfile profile, Duration budget, GraphPointBindings points, ScenarioService scenarios,
      java.util.function.Supplier<String> timeGrants, Optional<ScenarioWindowSource> sources,
      SamplingPublication publications, WindowPublication windows) {
    this.windows = windows;
    this.publications = publications;
    this.forms = new ScenarioPlanning(points, packages, semantic, budget, timeGrants, sources);
    this.scenarios = scenarios;
    this.points = points;
    this.drafts = drafts;
    this.intents = intents;
    this.saves = saves;
    this.packages = packages;
    this.semantic = semantic;
    this.planner = planner;
    this.profile = profile;
    // 冷启动整图预算必须在装配时校验，避免第一次保存才发现环境配置超限。
    HttpPackagePlanningClient.requireGraphBudget(budget);
    this.budget = budget;
  }

  public Created create(String bearer,String space,String request,String title) {
    return created(drafts.create(saves.authorize(bearer,space,true),request,title));
  }

  public Created queryCreate(String bearer,String space,String request) {
    var receipt = drafts.query(saves.authorize(bearer,space,false),"CREATE",request);
    if (receipt == null) throw new GraphException("GRAPH_REQUEST_NOT_FOUND",404);
    return created(receipt);
  }

  private static Created created(GraphWriteReceipt receipt) {
    return new Created(receipt.graphId(),receipt.requestId(),receipt.resultRevision());
  }

  public Collection<JsonNode> outputTargets(String bearer, String space) {
    saves.authorize(bearer, space, false);
    return points.directory(new Identity(space)).values();
  }

  public Map<String, String> publicationPreview(String bearer, String space, String graph, Revision revision) {
    var actor = saves.authorize(bearer, space, true);
    var candidate = publication(bearer, actor, graph, revision, false);
    return Map.of("graphId", graph, "graphRevision", revision.value(),
        "planFingerprint", candidate.graph().plan().planFingerprint().value());
  }

  /** 只编译已保存的原修订。此处产生待签发的计划，控制端仍须保管原意向并核实写者、目标和闭环。 */
  public SamplingPublication.Prepared publication(String bearer, GraphActor actor, String graph,
                                                   Revision revision, boolean pinned) {
    var original = drafts.snapshot(actor, graph, revision);
    var scope = ScenarioForms.scope(original.editorStateJson());
    if (windows != null && scope != null
        && Set.of(ScenarioForms.Kind.WINDOW, ScenarioForms.Kind.ALARM, ScenarioForms.Kind.METER,
            ScenarioForms.Kind.POWER).contains(scope.selection().kind())) {
      var checked = recheckEvent(bearer, actor, graph, revision, original, scope.selection().kind());
      var result = windows.prepare(actor, graph, revision, original, scope, checked);
      current(actor, graph, revision);
      return result;
    }
    if (publications == null || !"PARTIAL".equals(original.analysisState()) || scope == null
        || !Set.of(ScenarioForms.Kind.PRESSURE,
        ScenarioForms.Kind.REALTIME).contains(scope.selection().kind()))
      throw new GraphException("GRAPH_PLAN_NOT_VALID", 409);
    if (!pinned) current(actor, graph, revision);
    var grant = publications.authorize(actor, graph, revision, scope);
    var draft = GraphDocuments.input("publication", revision.value(), original.title(),
        original.graphJson(), original.editorStateJson());
    var space = new Identity(actor.spaceId());
    try {
      // 只对控制端回查的获准原修订生成标识。外部请求头和表单均不能指定复用范围。
      var recheck = pinned ? io.gewu.platform.json.PlanningFingerprint.of("sampling-publication-v1",
          List.of(actor.tenantId(), actor.orgId(), actor.spaceId(), actor.actorId(), actor.serviceActor(),
              graph, revision.value(), original.graphJson(), original.editorStateJson(), GraphDocuments.write(grant))) : null;
      long inspecting = System.nanoTime();
      var checked = forms.inspect(bearer, space, draft, scope, null, recheck);
      long inspected = System.nanoTime();
      if (!"PRECHECKED".equals(checked.projection().status()))
        throw new GraphException("SCENARIO_PRECHECK_REQUIRED", 409);
      var expanded = SamplingPublication.expand(draft, scope, grant, points.directory(space));
      var receipts = new java.util.concurrent.ConcurrentHashMap<String, HttpPackagePlanningClient.Receipt>();
      long planning = System.nanoTime();
      var analyzed = analyze(bearer, actor.spaceId(), expanded.graph(), List.of(), false, receipts, recheck);
      long planned = System.nanoTime();
      if ("FAILED".equals(analyzed.view().status())) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
      if (analyzed.plan() == null) throw new GraphException("SAMPLING_PLAN_NOT_VALID", 409);
      var evidence = new TreeMap<String, SamplingAdmission.Receipt>();
      receipts.forEach((id, row) -> evidence.put(id, new SamplingAdmission.Receipt(
          row.discovery(), row.discovered(), row.resolution(), row.resolved())));
      SamplingPublication.require(evidence.size() == analyzed.plan().nodes().size());
      var prepared = publications.verify(actor, graph, revision, original, draft, expanded,
          analyzed.plan(), analyzed.prepared(), grant, new SamplingAdmission(evidence));
      if (!grant.equals(publications.authorize(actor, graph, revision, scope)))
        throw new GraphException("SAMPLING_PUBLICATION_DENIED", 403);
      if (!pinned) current(actor, graph, revision);

      // 两轮规划的输入不同。分别记录预检和带目标整图的实际解析数与耗时，不输出图内容和授权。
      org.slf4j.LoggerFactory.getLogger(getClass()).info(
          "sampling-plan revision={} draftDiscover={} draftResolve={} draftUs={} expandedPairs={} expandedUs={} plan={}",
          revision.value(), checked.semantic().discovered().size(), checked.semantic().nodes().size(),
          (inspected - inspecting) / 1000, receipts.size(), (planned - planning) / 1000, analyzed.plan().planFingerprint().value());
      return prepared;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    }
  }

  public record PointInput(String nodeId, String portId, String assetId, String businessPointId) {}
  public record PointInputs(String spaceId, String graphId, String revision, String planFingerprint,
                            List<PointInput> inputs) {}

  /** 仅返回当前已保存计划实际使用的点与端口。重核冻结引用，不能从可编辑的布局或点码推断来源。 */
  public PointInputs pointInputs(String bearer, String space, String graph, Revision revision) {
    var actor = saves.authorize(bearer, space, false);
    current(actor, graph, revision);
    var snapshot = drafts.snapshot(actor, graph, revision);
    var plan = GraphPlanStorage.plan(snapshot.analysisJson());
    if (plan == null || !SamplingPlan.uses(plan)) throw new GraphException("POINT_PLAN_REQUIRED", 409);
    var graphInput = GraphRunPreparation.verifyGraph(snapshot, revision, plan);
    var checked = checkedResources(bearer, actor, graphInput);
    var inputs = new ArrayList<PointInput>();
    for (var spec : plan.nodes()) {
      if (!checked.contexts().get(spec.resolved().nodeId()).resources().equals(spec.resourceSnapshots()))
        throw new GraphException("GRAPH_PLAN_CHANGED", 409);
      if (spec.role() != Role.SOURCE) continue;
      if (!"asset.input".equals(spec.resolved().operatorType()) || spec.resourceSnapshots().size() != 1)
        throw new GraphException("POINT_INPUT_UNRESOLVED", 409);
      inputs.addAll(pointInputs(spec.resolved().nodeId().value(), spec.resourceSnapshots().values().iterator().next()));
    }
    current(actor, graph, revision);
    return new PointInputs(space, graph, revision.value(), plan.planFingerprint().value(), List.copyOf(inputs));
  }

  static List<PointInput> pointInputs(String nodeId, ResourceSnapshot source) {
    if (!source.permittedActions().contains("readPoints")) throw new GraphException("POINT_INPUT_UNRESOLVED", 409);
    var rows = new ArrayList<PointInput>();
    source.description().values().forEach((asset, member) -> {
      var points = (PublicValue.ObjectValue) ((PublicValue.ObjectValue) member).values().get("points");
      points.values().forEach((role, value) -> {
        var id = (PublicValue.TextValue) ((PublicValue.ObjectValue) value).values().get("id");
        rows.add(new PointInput(nodeId, role, asset, id.value()));
      });
    });
    return rows;
  }

  public GraphDraftStore.Page directory(String bearer, String space, String after) {
    return drafts.directory(saves.authorize(bearer, space, false), after);
  }

  public DraftView get(String bearer,String space,String graph) {
    var draft = drafts.get(saves.authorize(bearer,space,false),graph);
    var snapshot = draft.snapshot();
    return new DraftView(draft.graphId(),draft.revision(),snapshot.title(),snapshot.graphJson(),snapshot.editorStateJson(),
        editingView(snapshot.analysisJson()), GraphDocuments.read(snapshot.analysisJson()).get("templateSource"));
  }

  public DraftView revision(String bearer, String space, String graph, Revision revision) {
    var actor = saves.authorize(bearer, space, false);
    var snapshot = drafts.snapshot(actor, graph, revision);
    return new DraftView(graph, revision.value(), snapshot.title(), snapshot.graphJson(), snapshot.editorStateJson(),
        editingView(snapshot.analysisJson()), GraphDocuments.read(snapshot.analysisJson()).get("templateSource"));
  }

  public Object scenarioForms(String bearer, String space) {
    saves.authorize(bearer, space, false);
    return ScenarioForms.catalog();
  }

  public ScenarioForms.Form applyForm(String bearer, String space, String graph, JsonNode request)
      throws InterruptedException {
    var actor = saves.authorize(bearer, space, true);
    if (request.has("powerTarget"))
      GraphDocuments.exact(request, "saveId", "expectedRevision", "title", "selection", "packages", "template",
          "powerTarget");
    else if (request.has("alarmTarget"))
      GraphDocuments.exact(request, "saveId", "expectedRevision", "title", "selection", "packages", "template",
          "alarmTarget");
    else GraphDocuments.exact(request, "saveId", "expectedRevision", "title", "selection", "packages", "template");
    var expected = new Revision(GraphDocuments.string(request, "expectedRevision"));
    current(actor, graph, expected);

    PreparedGraphSnapshot template = null;
    var ref = request.get("template");
    if (!ref.isNull()) {
      GraphDocuments.exact(ref, "graphId", "revision");
      template = drafts.snapshot(actor, GraphDocuments.string(ref, "graphId"),
          new Revision(GraphDocuments.string(ref, "revision")));
    }
    var result = forms.form(bearer, space, request, template);
    current(actor, graph, expected);
    return result;
  }

  /** 打开草稿时从同一份已校验的冻结材料投影字段，避免重新执行插件或混用当前目录里的新包。 */
  private static JsonNode editingView(String stored) {
    var projection = GraphPlanStorage.view(stored);
    if (!"VALID".equals(projection.path("status").asText())) return projection;

    var plan = GraphPlanStorage.plan(stored);
    if (plan == null) return projection;

    var bindings = new HashMap<String, NodeSpec>();
    for (var spec : plan.nodes()) bindings.put(spec.resolved().nodeId().value(), spec);
    var shapes = new TreeMap<String, io.gewu.platform.sdk.PortShape>();
    bindings.forEach((id, spec) -> shapes.put(id, spec.resolved().portShape()));
    var inputs = PortGuidance.candidates(shapes);
    for (var node : projection.path("nodes")) {
      var spec = bindings.get(node.path("nodeId").asText());
      if (spec == null || !spec.resolved().packageDigest().value().equals(node.path("packageDigest").asText())
          || !spec.catalogGeneration().value().equals(node.path("catalogGeneration").asText())
          || !spec.validationAttempt().value().equals(node.path("validationAttempt").asText())) continue;

      for (var port : node.path("ports")) {
        if (!(port instanceof tools.jackson.databind.node.ObjectNode object)) continue;
        var resolved = spec.resolved();
        var id = port.path("portId").asText();
        var declaration = resolved.portShape().ports().stream().filter(p -> p.portId().equals(id)
            && p.direction().name().equals(port.path("direction").asText())).findFirst().orElse(null);
        if (declaration == null) continue;

        var contract = resolved.outputContracts().get(id);
        var guidance = PortGuidance.project(resolved.nodeId().value(), declaration, contract, inputs);
        object.set("guidance", GraphDocuments.read(GraphDocuments.write(guidance)));
        if (contract != null) object.set("fields", GraphDocuments.read(GraphDocuments.write(fields(contract))));
      }
    }
    return projection;
  }

  public Preview preview(String bearer,String space,String graph,DraftInput input) throws InterruptedException {
    var actor = saves.authorize(bearer,space,true);
    AlarmOutput.checkEdit(input, current(actor,graph,input.expected()).snapshot());
    var result = analyzeDraft(bearer, space, input, true);
    // 规划期间允许其他编辑者保存。不让迟到的分析继续声称基于当前修订。
    current(actor,graph,input.expected());
    return preview(graph, input, result);
  }

  /** 表单和画布共用编辑原文与编译证据。仅从当前已保存修订取比较基线，不接收客户端历史计划。 */
  public GraphExplanation explain(String bearer, String space, String graph, DraftInput input)
      throws InterruptedException {
    var actor = saves.authorize(bearer, space, true);
    var base = current(actor, graph, input.expected()).snapshot();

    AlarmOutput.checkEdit(input, base);
    var compiled = analyzeDraft(bearer, space, input, true);
    var scope = points.pressureScope(bearer, new Identity(space), input.editorStateJson());
    var result = GraphExplanation.compare(preview(graph, input, compiled), input, base,
        compiled.plan(), compiled.declarations(), compiled.prepared().contexts(), scope);

    current(actor, graph, input.expected());
    return result;
  }

  private static Preview preview(String graph, DraftInput input, Analyzed result) {
    var fingerprint = PreparedGraphSnapshot.digest(List.of(graph,input.expected().value(),input.title(),
        input.graphJson(),input.editorStateJson())).value();
    return new Preview(graph,input.saveId(),input.expected().value(),fingerprint,result.view(),result.scenario());
  }

  /** 只读报告绑定明确修订。当前草稿指针、最新包和浏览器传来的分析均不能替代原材料。 */
  public ContractReport contractReport(String bearer, String space, String graph, Revision revision) {
    var actor = saves.authorize(bearer, space, false);
    var snapshot = drafts.snapshot(actor, graph, revision);
    var projection = GraphPlanStorage.view(snapshot.analysisJson());
    if (!snapshot.analysisState().equals(projection.path("status").asText())
        || !projection.path("diagnostics").isArray()) {
      throw new GraphException("GRAPH_STORED_PLAN_INVALID", 502);
    }

    var input = GraphDocuments.input("contract-report", revision.value(), snapshot.title(),
        snapshot.graphJson(), snapshot.editorStateJson());
    var ports = new HashMap<String,List<Port>>();
    for (var node : projection.path("nodes")) {
      var found = new ArrayList<Port>();
      for (var port : node.path("ports")) found.add(GraphDocuments.decode(port.toString(),Port.class));
      ports.put(node.path("nodeId").asText(),List.copyOf(found));
    }
    var bindings = input.graph().nodes().stream()
        .map(node -> new ContractBinding(node.nodeId(), node.packageBinding().operatorType(),
            node.packageBinding().digest(), Long.toString(node.packageBinding().generation()),ports.getOrDefault(node.nodeId(),List.of())))
        .toList();
    var issues = new ArrayList<Issue>();
    for (var issue : projection.path("diagnostics")) {
      issues.add(GraphDocuments.decode(issue.toString(), Issue.class));
    }

    var plan = GraphPlanStorage.plan(snapshot.analysisJson());
    String evidence = "NO_PLAN";
    if (plan != null) {
      GraphRunPreparation.verifyGraph(snapshot, revision, plan);
      evidence = "FROZEN_PLAN";
    } else if (snapshot.analysisState().equals("VALID")) {
      evidence = "HISTORICAL_SUMMARY";
    }
    return new ContractReport(graph, revision.value(), snapshot.fingerprint().value(), snapshot.analysisState(),
        evidence, plan == null ? null : plan.planFingerprint().value(), bindings, List.copyOf(issues));
  }

  /** 发布和启动每次重取包规划回执、目标许可和冻结快照。任何代次漂移均不得以新计划替换原计划。 */
  public Map<AssetBindingSnapshot.SnapshotRef, AssetBindingSnapshot> recheckPointPlan(
      String bearer, GraphActor actor, String graph, Revision revision, ExecutionPlan frozen) {
    current(actor, graph, revision);
    var result = recheckPublishedPointPlan(bearer, actor, graph, revision, frozen);
    current(actor, graph, revision);
    return result;
  }

  /** 运行期间只复核已冻结图请求的资源许可，不为每条输入启动新的规划进程。调用方先验证原计划和图用途。 */
  public void recheckPointAccess(String bearer, GraphActor actor, LogicalGraph graph) {
    checkedResources(bearer, actor, graph);
  }

  private GraphPointBindings.Result checkedResources(String bearer, GraphActor actor, LogicalGraph graph) {
    var space = new Identity(actor.spaceId());
    try {
      var result = points.prepare(bearer, space, graph, profile.context(space),
          System.nanoTime() + budget.toNanos(), profile);
      if (!result.failures().isEmpty()) {
        throw new GraphException(result.failures().values().iterator().next().code(), 403);
      }
      return result;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    }
  }

  /** 受控发布端口只重编译已保存的指定修订，包、精确资产和目标权限仍按本次调用核对。 */
  public Map<AssetBindingSnapshot.SnapshotRef, AssetBindingSnapshot> recheckPublishedPointPlan(
      String bearer, GraphActor actor, String graph, Revision revision, ExecutionPlan frozen) {
    return Map.copyOf(recheckResources(bearer, actor, graph, revision, frozen).snapshots());
  }

  /** 只导出本次重新编译所用的引用与保存稿意图。目标原文必须由控制侧再次对照计划摘要。 */
  public SamplingResources samplingResources(String bearer, GraphActor actor, String graph,
      Revision revision, ExecutionPlan frozen, boolean published) {
    if (!actor.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN", 403);
    if (!published) current(actor, graph, revision);
    var resources = recheckResources(bearer, actor, graph, revision, frozen);
    var snapshot = drafts.snapshot(actor, graph, revision);
    var intents = GraphDocuments.read(snapshot.editorStateJson()).path("pointIntents");
    var targets = points.directory(new Identity(actor.spaceId()));
    var outputs = new TreeMap<String, SamplingResources.Selection>();
    for (var spec : frozen.nodes()) {
      if (spec.role() != Role.SINK) continue;
      var target = spec.resourceSnapshots().values().iterator().next();
      if (!target.permittedActions().contains("point.write")) continue;

      var id = spec.resolved().nodeId().value();
      var intent = intents.path(id);
      var row = targets.get(target.resourceId().value());
      if (row == null || !row.path("id").equals(intent.path("target"))
          || !row.path("bindingRevision").equals(intent.path("bindingRevision")))
        throw new GraphException("POINT_SCOPE_MISMATCH", 409);
      outputs.put(id, new SamplingResources.Selection(
          new Revision(GraphDocuments.string(intent, "scopeRevision")).value(), GraphDocuments.write(row),
          selectedAssets(intent.path("excluded")), selectedAssets(intent.path("create"))));
    }

    var refs = resources.sampling().values().stream().map(MultiRoleSnapshot::ref).distinct()
        .sorted(Comparator.comparing(ref -> ref.contentDigest().value())).toList();
    if (!published) current(actor, graph, revision);
    return new SamplingResources(refs, outputs);
  }

  private static List<String> selectedAssets(JsonNode ids) {
    if (!ids.isArray() || ids.size() > 1000) throw new GraphException("POINT_SCOPE_MISMATCH", 409);
    return ids.valueStream().map(id -> new Identity(id.asString("")).value()).toList();
  }

  GraphPointBindings.Result recheckResources(
      String bearer, GraphActor actor, String graph, Revision revision, ExecutionPlan frozen) {
    var snapshot = drafts.snapshot(actor, graph, revision);
    var input = GraphDocuments.input("point-check", revision.value(), snapshot.title(),
        snapshot.graphJson(), snapshot.editorStateJson());

    Analyzed current;
    try {
      current = analyze(bearer, actor.spaceId(), input);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    }
    if ("FAILED".equals(current.view().status())) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    if (current.view().diagnostics().stream().anyMatch(issue -> "TARGET_SCOPE_DENIED".equals(issue.code()))) {
      throw new GraphException("TARGET_SCOPE_DENIED", 403);
    }
    if (!frozen.equals(current.plan())) throw new GraphException("GRAPH_PLAN_CHANGED", 409);

    // 试算使用本次重编译已核权的同一份快照，不能再次读取最新绑定。
    return current.prepared();
  }

  private GraphDraft current(GraphActor actor,String graph,Revision expected) {
    var draft = drafts.get(actor,graph);
    if (!expected.value().equals(draft.revision()))
      throw new GraphException("GRAPH_REVISION_CONFLICT",409);
    return draft;
  }

  public PressureScope.Check pressurePreflight(String bearer, String space, JsonNode intent)
      throws InterruptedException {
    saves.authorize(bearer, space, true);
    var id = new Identity(space);
    return PressureScope.preflight(intent, id, points.assets(bearer, id));
  }

  public PressureScope.Changes pressureChanges(String bearer, String space, String graph,
                                               Revision before, Revision after) {
    var actor = saves.authorize(bearer, space, false);
    var previous = drafts.snapshot(actor, graph, before);
    var next = drafts.snapshot(actor, graph, after);
    return PressureScope.compare(pressure(previous), pressure(next));
  }

  private static JsonNode pressure(PreparedGraphSnapshot snapshot) {
    return GraphDocuments.read(snapshot.editorStateJson()).get("pressureScope");
  }

  /** 批次由已保存的不可变修订确定，按原项号独立查证。未提交项只能在原图仍为当前修订时创建。 */
  public JsonNode pressureItem(String bearer, String space, String graph, Revision revision,
                               int index, boolean create) throws InterruptedException {
    var actor = saves.authorize(bearer, space, create);
    var base = drafts.snapshot(actor, graph, revision);
    var scope = pressure(base);
    if (scope == null || index < 0 || !scope.path("plans").has(index))
      throw new GraphException("PRESSURE_ITEM_NOT_FOUND", 404);

    String request = PreparedGraphSnapshot.digest(List.of(graph, revision.value(), Integer.toString(index))).value();
    var receipt = scenarios.pressureReceipt(actor, request);
    if (receipt != null) return receipt;
    if (!create) throw new GraphException("PRESSURE_RECEIPT_NOT_FOUND", 404);

    var id = new Identity(space);
    var initial = PressureScope.initial(scope, index, id, points.assets(bearer, id), base.title());
    return scenarios.pressureDraft(actor, graph, revision.value(), request, index, initial);
  }

  public SaveView save(String bearer,String space,String graph,DraftInput input) throws InterruptedException {
    var actor = saves.authorize(bearer,space,true);
    var previous = intents.query(actor,input.saveId());
    if (previous != null) return replay(bearer,space,graph,input,previous);
    // 实例来源由首次建图事务生成，后续只从本图已提交版本延续，忽略可编辑布局中的同名字段。
    var base = drafts.get(actor,graph);
    var source = GraphDocuments.read(base.snapshot().analysisJson()).get("templateSource");
    var editor = GraphDocuments.read(input.editorStateJson());
    var previousEditor = GraphDocuments.read(base.snapshot().editorStateJson());
    AlarmOutput.checkEdit(input, base.snapshot());
    boolean pressure = editor.has("pressureScope") || previousEditor.has("pressureScope");
    boolean upgrade = editor.has("parameterUpgrade") || previousEditor.has("parameterUpgrade");
    if ((pressure || upgrade) && !base.revision().equals(input.expected().value()))
      throw new GraphException("GRAPH_REVISION_CONFLICT", 409);

    // 预检不授予写权。新请求重新核对资产，已接纳的保存由上方原意图查证，避免补绑后重裁历史请求。
    if (pressure) {
      points.pressureScope(bearer, new Identity(space), input.editorStateJson());
      PressureScope.confirmRemovals(previousEditor.get("pressureScope"), editor.get("pressureScope"));
    }
    if (upgrade) scenarios.verifyUpgrade(actor, base.snapshot(), input);

    var analysis = analyze(bearer,space,input);
    if (analysis.view().status().equals("FAILED")) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE",503);
    // 缺少节点发现证明时，配置还不能进入持久图。保留编辑期诊断，由用户修复后重新保存。
    // 已获配置证明的草稿仍可保存无效连线，原执行计划的准入继续独立校验。
    if (analysis.view().nodes().size() != input.graph().nodes().size()) {
      // 分析期间可能有同一请求进入持久协调。若已有责任，沿原意图返回结果。
      var accepted = intents.query(actor,input.saveId());
      if (accepted != null) return replay(bearer,space,graph,input,accepted);
      throw new GraphException("GRAPH_CONFIGURATION_NOT_ADMITTED",422);
    }
    PreparedGraphSnapshot prepared;
    try {
      var document = GraphPlanStorage.store(analysis.view(),analysis.plan());
      if (analysis.scenario() != null && Set.of(ScenarioForms.Kind.WINDOW,
          ScenarioForms.Kind.ALARM, ScenarioForms.Kind.METER, ScenarioForms.Kind.POWER).contains(analysis.scenario().kind())
          && "PRECHECKED".equals(analysis.scenario().status())
          && input.graph().nodes().stream().anyMatch(n -> n.nodeId().equals("source"))) {
        document.put(eventFingerprint(analysis.scenario().kind()), analysis.scenario().fingerprint());
        // 完整告警、表底和功率图只受理新保存的试算证明。单独绑定空间、图和结果修订，发布许可不授予试算权。
        var trialKey = trialFingerprint(analysis.scenario().kind());
        if (trialKey != null) {
          var next = new java.math.BigInteger(input.expected().value()).add(java.math.BigInteger.ONE);
          document.put(trialKey, scenarioTrialProof(space, graph, next.toString(), analysis.scenario()));
        }
      }
      if (source != null) document.set("templateSource",source);
      prepared = input.withAnalysis(analysis.view().status(),document);
    } catch (IllegalArgumentException tooLarge) {
      throw new GraphException("GRAPH_SNAPSHOT_LIMIT",413);
    }
    try {
      return view(saves.submit(bearer,actor,input.saveId(),graph,input.expected(),prepared,input.bindings()));
    } catch (GraphException race) {
      if (!race.code().equals("GRAPH_SAVE_REQUEST_CONFLICT")) throw race;
      // 首次并发分析可能观察到不同能力证据。使用原意图保留的提交输入核对请求，不用新报告覆盖原报告。
      var accepted = intents.query(actor,input.saveId());
      if (accepted == null) throw race;
      return replay(bearer,space,graph,input,accepted);
    }
  }

  private SaveView replay(String bearer,String space,String graph,DraftInput input,GraphSaveIntent prior) {
    if (!prior.graphId().equals(graph) || !prior.expectedRevision().equals(input.expected().value())
        || !prior.title().equals(input.title()) || !prior.graphJson().equals(input.graphJson())
        || !prior.editorStateJson().equals(input.editorStateJson()))
      throw new GraphException("GRAPH_SAVE_REQUEST_CONFLICT",409);
    if (Set.of("COMMITTED","ABORTED").contains(prior.phase()))
      return view(new GraphSaveCoordinator.Progress(prior,null));
    return view(saves.resume(bearer,space,input.saveId()));
  }

  public SaveView query(String bearer,String space,String request) {
    var intent = intents.query(saves.authorize(bearer,space,false),request);
    if (intent == null) throw new GraphException("GRAPH_SAVE_NOT_FOUND",404);
    return view(new GraphSaveCoordinator.Progress(intent,null));
  }

  public SaveView resume(String bearer,String space,String request) { return view(saves.resume(bearer,space,request)); }
  public SaveView cancel(String bearer,String space,String request) { return view(saves.cancel(bearer,space,request)); }

  private static SaveView view(GraphSaveCoordinator.Progress result) {
    var row = result.intent();
    String revision = row.phase().equals("COMMITTED") ? GraphRevisions.next(new Revision(row.expectedRevision())).value() : null;
    return new SaveView(row.operationId(),row.saveId(),row.graphId(),row.expectedRevision(),row.phase(),row.reason(),
        result.waitingCode(),revision,row.analysisState());
  }

  private Analyzed analyze(String bearer,String space,DraftInput input) throws InterruptedException {
    return analyzeDraft(bearer, space, input, false);
  }

  private Analyzed analyzeDraft(String bearer, String space, DraftInput input, boolean preview)
      throws InterruptedException {
    var scope = ScenarioForms.scope(input.editorStateJson());
    if (scope == null) return analyze(bearer, space, input.graph(), input.terminals(), preview);

    var result = forms.inspect(bearer, new Identity(space), input, scope);
    var issues = result.issues();
    boolean unavailable = issues.stream().anyMatch(issue -> Set.of("NODE_DISCOVERY_UNAVAILABLE",
        "NODE_RESOLUTION_UNAVAILABLE").contains(issue.code()));
    // 只持久化包配置证明和诊断。实时成员、点位和时间许可不写入草稿，更不能替代冻结执行计划。
    var status = unavailable ? "FAILED" : result.projection().status().equals("BLOCKED") ? "INVALID" : "PARTIAL";
    var view = new Analysis(status, issues, projectNodes(result.semantic(), preview), null);
    var prepared = new GraphPointBindings.Result(result.contexts(), Map.of(), Map.of(), Map.of());
    return new Analyzed(view, null, result.semantic().discovered(), prepared, result.projection());
  }

  /** 隔离宿主已取得调试权限。这里重新读取同一主体的图、资产、精确包和时间许可，不发放运行许可。 */
  public ScenarioWindowSource.Checked recheckScenarioTrial(String bearer, GraphActor actor, String graph,
      Revision revision, PreparedGraphSnapshot original) {
    var scope = ScenarioForms.scope(original.editorStateJson());
    if (scope != null && trialFingerprint(scope.selection().kind()) != null)
      return recheckEvent(bearer, actor, graph, revision, original, scope.selection().kind(), true);
    return recheckEvent(bearer, actor, graph, revision, original, ScenarioForms.Kind.WINDOW);
  }

  private static String trialFingerprint(ScenarioForms.Kind kind) {
    return switch (kind) {
      case ALARM -> "alarmTrialFingerprint";
      case METER -> "meterTrialFingerprint";
      case POWER -> "powerTrialFingerprint";
      default -> null;
    };
  }

  private static String scenarioTrialProof(String space, String graph, String revision, ScenarioPlanning.Projection projection) {
    var domain = switch (projection.kind()) {
      case METER -> "isolated-meter-revision-v1";
      case ALARM -> "isolated-alarm-revision-v1";
      case POWER -> "isolated-power-revision-v1";
      default -> throw new GraphException("GRAPH_PLAN_NOT_VALID", 409);
    };
    return io.gewu.platform.json.PlanningFingerprint.of(domain,
        List.of(space, graph, revision, projection.fingerprint())).value();
  }

  private static String eventFingerprint(ScenarioForms.Kind kind) {
    if (kind == ScenarioForms.Kind.POWER) return "powerPublicationFingerprint";
    if (kind == ScenarioForms.Kind.METER) return "meterPublicationFingerprint";
    return kind == ScenarioForms.Kind.ALARM ? "alarmPublicationFingerprint" : "scenarioTrialFingerprint";
  }

  private ScenarioWindowSource.Checked recheckEvent(String bearer, GraphActor actor, String graph,
      Revision revision, PreparedGraphSnapshot original, ScenarioForms.Kind kind) {
    return recheckEvent(bearer, actor, graph, revision, original, kind, false);
  }

  private ScenarioWindowSource.Checked recheckEvent(String bearer, GraphActor actor, String graph,
      Revision revision, PreparedGraphSnapshot original, ScenarioForms.Kind kind, boolean isolated) {
    var reader = saves.authorize(bearer, actor.spaceId(), false);
    if (!reader.tenantId().equals(actor.tenantId()) || !reader.orgId().equals(actor.orgId())
        || !reader.spaceId().equals(actor.spaceId()) || !reader.actorId().equals(actor.actorId())
        || (isolated || kind == ScenarioForms.Kind.POWER) && !reader.serviceActor().equals(actor.serviceActor()))
      throw new GraphException("ACCESS_DENIED", 403);
    if (!current(reader, graph, revision).snapshot().equals(original))
      throw new GraphException("GRAPH_REVISION_CONFLICT", 409);
    var scope = ScenarioForms.scope(original.editorStateJson());
    var report = GraphDocuments.read(original.analysisJson());
    var proofField = isolated ? trialFingerprint(kind) : eventFingerprint(kind);
    if (scope == null || scope.selection().kind() != kind
        || !"PARTIAL".equals(original.analysisState()) || !report.hasNonNull(proofField))
      throw new GraphException("GRAPH_PLAN_NOT_VALID", 409);

    var input = GraphDocuments.input("trial", revision.value(), original.title(), original.graphJson(),
        original.editorStateJson());
    try {
      var capture = new ScenarioPlanning.Capture();
      var result = forms.inspect(bearer, new Identity(actor.spaceId()), input, scope, capture);
      if (result.issues().stream().anyMatch(issue -> "NODE_DISCOVERY_UNAVAILABLE".equals(issue.code())
          || "NODE_RESOLUTION_UNAVAILABLE".equals(issue.code())))
        throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
      if (result.source() == null || !"PRECHECKED".equals(result.projection().status()))
        throw new GraphException("SCENARIO_TRIAL_PLAN_CHANGED", 409);
      var verified = isolated ? scenarioTrialProof(actor.spaceId(), graph, revision.value(), result.projection())
          : result.projection().fingerprint();
      if (!GraphDocuments.string(report, proofField).equals(verified))
        throw new GraphException("SCENARIO_TRIAL_PLAN_CHANGED", 409);
      current(reader, graph, revision);
      return new ScenarioWindowSource.Checked(result.source(), result.semantic(), capture);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    }
  }

  /** 单节点调试的三节点图沿用正式包解析、端口契约及阶段规划，不创建草稿或图用途。 */
  public ExecutionPlan planNodeSample(String bearer,String space,LogicalGraph graph) {
    try {
      var result = analyze(bearer,space,graph,List.of());
      if (result.plan() != null) return result.plan();
      if (result.view().status().equals("FAILED")) throw new GraphException("DEBUG_NODE_PLANNING_UNAVAILABLE",503);
      throw new GraphException("DEBUG_NODE_PORT_CONTRACT_REJECTED",422);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("DEBUG_NODE_PLANNING_UNAVAILABLE",503);
    }
  }

  private Analyzed analyze(String bearer,String space,LogicalGraph graph,List<TerminalSpec> terminals) throws InterruptedException {
    return analyze(bearer, space, graph, terminals, false);
  }

  private Analyzed analyze(String bearer, String space, LogicalGraph graph, List<TerminalSpec> terminals,
      boolean previewFields) throws InterruptedException {
    return analyze(bearer, space, graph, terminals, previewFields, null, null);
  }

  private Analyzed analyze(String bearer, String space, LogicalGraph graph, List<TerminalSpec> terminals,
      boolean previewFields, Map<String, HttpPackagePlanningClient.Receipt> receipts, PackageDigest recheck)
      throws InterruptedException {
    if (graph.nodes().isEmpty() && graph.edges().isEmpty() && terminals.isEmpty())
      return new Analyzed(new Analysis("PARTIAL", List.of(new Issue("GRAPH_EMPTY", "ERROR", null, null, null, null)),
          List.of(), null), null, Map.of(), new GraphPointBindings.Result(Map.of(), Map.of(), Map.of(), Map.of()), null);
    var spaceId = new Identity(space);
    var context = profile.context(spaceId);
    long deadline = System.nanoTime() + budget.toNanos();
    var prepared = points.prepare(bearer, spaceId, graph, context, deadline, profile);
    var remaining = Duration.ofNanos(deadline - System.nanoTime());
    if (remaining.toMillis() < 500) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
    var calls = recheck != null ? packages.sampling(bearer, spaceId, prepared.contexts(), remaining, recheck, receipts)
        : receipts == null ? packages.bind(bearer, spaceId, prepared.contexts(), remaining)
        : packages.capture(bearer, spaceId, prepared.contexts(), remaining, receipts);
    var resolved = semantic.analyze(graph, calls, prepared.failures());
    var generated = planner.plan(resolved,profile.approved(spaceId,resolved),terminals,profile.capabilities(),
        context.resources(), prepared.contexts());
    var issues = new LinkedHashSet<Issue>();
    var semanticErrors = new HashSet<StagePlanner.Issue>();
    for (var issue : resolved.issues()) {
      var detail = issue.detail();
      var severity = detail == null ? Diagnostic.Severity.ERROR : detail.severity();
      // 生成计划时已确认审计终结覆盖这个未连接输出，用户只查看仍然成立的诊断。
      if (generated.plan() != null && issue.code().equals("OUTPUT_CARDINALITY") &&
          terminals.stream().anyMatch(t -> t.output().nodeId().value().equals(issue.nodeId())
              && t.output().portId().value().equals(issue.portId()))) continue;
      String field = issue.fieldPath() != null || detail == null ? issue.fieldPath() : detail.location().jsonPointer();
      issues.add(new Issue(issue.code(),severity.name(),issue.nodeId(),issue.edgeId(),issue.portId(),field));
      if (severity == Diagnostic.Severity.ERROR)
        semanticErrors.add(new StagePlanner.Issue(issue.code(),issue.nodeId(),issue.edgeId(),issue.portId()));
    }
    // 阶段规划会回传导致计划拒绝的语义错误，工作台保留包含字段位置的原始诊断。
    for (var issue : generated.issues())
      if (!semanticErrors.contains(issue))
        issues.add(new Issue(issue.code(),"ERROR",issue.nodeId(),issue.edgeId(),issue.portId(),null));
    var discovered = projectNodes(resolved, previewFields);
    boolean unavailable = issues.stream().anyMatch(issue -> Set.of("NODE_DISCOVERY_UNAVAILABLE","NODE_RESOLUTION_UNAVAILABLE")
        .contains(issue.code()));
    var plan = generated.plan();
    String state = unavailable ? "FAILED" : plan == null ? "INVALID" : "VALID";
    return new Analyzed(new Analysis(state, List.copyOf(issues), discovered, plan == null ? null : project(plan)),
        plan, resolved.discovered(), prepared, null);
  }

  private static List<Node> projectNodes(GraphSemanticAnalyzer.Result resolved, boolean previewFields) {
    var shapes = new TreeMap<String, io.gewu.platform.sdk.PortShape>();
    if (previewFields) resolved.discovered().forEach((id, n) -> shapes.put(id, n.ports()));
    var inputs = PortGuidance.candidates(shapes);
    return resolved.discovered().values().stream().map(node -> new Node(node.nodeId(),node.binding().digest(),
        Long.toString(node.binding().generation()),node.validationAttempt().value(),node.canonicalConfigJson(),
        node.ports().ports().stream().map(port -> {
          // 仅编辑期预览返回字段提示，保存材料和固定计划的编码不随页面调整。
          var source = previewFields ? resolved.nodes().get(node.nodeId()) : null;
          var contract = source == null ? null : source.outputContracts().get(port.portId());
          return new Port(port.portId(), port.direction().name(), fields(contract),
              previewFields ? PortGuidance.project(node.nodeId(), port, contract, inputs) : null);
        }).toList())).toList();
  }

  static Plan project(ExecutionPlan plan) {
    return new Plan(plan.graphFingerprint().value(),plan.planningInputFingerprint().value(),plan.planFingerprint().value(),
        plan.stages().stream().map(GraphWorkbenchService::stage).toList(),
        plan.exchanges().stream().map(exchange -> new Exchange(exchange.exchangeId().value(),exchange.edge().edgeId().value(),
            exchange.fromStage().value(),exchange.toStage().value(),exchange.mode().name(),exchange.orderingProfile().value(),
            exchange.edge().from().portId().value(),exchange.edge().to().portId().value(),
            exchange.edge().contract().contractId().value())).toList(),
        plan.terminals().stream().map(terminal -> new Terminal(terminal.output().nodeId().value(),
            terminal.output().portId().value(),terminal.mode().name())).toList(),
        SamplingPlan.uses(plan) ? SamplingPlan.compile(plan) : null);
  }

  private static Stage stage(StageSpec spec) {
    var demands = spec.demands();
    var partition = demands.partition();
    return new Stage(spec.stageId().value(),spec.nodeIds().stream().map(Identity::value).toList(),spec.role().name(),
        spec.internalEdges().stream().map(edge -> edge.edgeId().value()).toList(),
        partition.keyDomain() == null ? null : partition.keyDomain().value(),
        partition.keySemantics() == null ? List.of() : partition.keySemantics().fields(),
        demands.time().profile().value(),demands.asyncMode().name());
  }
}
