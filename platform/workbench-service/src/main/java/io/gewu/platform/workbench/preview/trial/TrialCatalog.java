package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 离线联验材料按已授权主体和精确图修订独立预置。仅接受包服务两次原文及资产侧冻结正文。 */
public final class TrialCatalog {
  public record ProofPair(String discovery, String discovered, String resolution, String resolved) {}
  public record Bundle(Connector source, String partitionDigest, String partitions,
                       Map<String, ProofPair> proofs, String snapshotId, String groupId,
                       String bindingRevision, String bindingDigest, String bindingJson,
                       String targetRevision, List<TrialReplay.Script> scripts) {}
  public record Candidate(TrialPlan plan, TrialPlan.Impact impact, List<TrialReplay.Script> scripts) {
    TrialReplay.Script script(Trial trial) {
      var matches = scripts.stream().filter(s -> s.sampleVersion().equals(trial.sampleVersion())
          && s.clockScriptId().equals(trial.clockScriptId()) && s.expectationId().equals(trial.expectationId())).toList();
      require(matches.size() == 1, "TRIAL_SCRIPT_REQUIRED");
      return matches.get(0);
    }
  }

  private final Path root;
  private final GraphRunPreparation preparation;
  private final GraphDraftStore drafts;
  private final Optional<GraphWorkbenchService> workbench;

  public TrialCatalog(Path root, GraphRunPreparation preparation, GraphDraftStore drafts) {
    this(root, preparation, drafts, Optional.empty());
  }

  public TrialCatalog(Path root, GraphRunPreparation preparation, GraphDraftStore drafts,
                      Optional<GraphWorkbenchService> workbench) {
    if (!root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalStateException("TRIAL_DIRECTORY_REQUIRED");
    this.root = root;
    this.preparation = preparation;
    this.drafts = drafts;
    this.workbench = workbench;
  }

  static String file(GraphActor actor, GraphRef graph) {
    return PlanningFingerprint.of("trial-catalog", List.of(actor.tenantId(), actor.orgId(), actor.spaceId(),
        actor.actorId(), graph.graphId(), graph.graphRevision())).value().substring(7) + ".json";
  }

  public Candidate current(GraphActor actor, GraphRef graph) throws IOException {
    return current(null, actor, graph);
  }

  Candidate current(String bearer, GraphActor actor, GraphRef graph) throws IOException {
    var draft = drafts.get(actor, graph.graphId());
    require(actor.spaceId().equals(graph.spaceId()) && draft.revision().equals(graph.graphRevision()),
        "GRAPH_REVISION_CONFLICT");
    // 只受理新保存的完整场景原图。旧发布证明、缺少分支的草稿都不能回退为三节点试算。
    var analysis = GraphDocuments.read(draft.snapshot().analysisJson());
    var kind = GraphDocuments.read(draft.snapshot().editorStateJson()).path("scenarioPlan")
        .path("selection").path("kind").asString("");
    var scenarios = Map.of("METER", "meter", "ALARM", "alarm", "POWER", "power");
    scenarios.forEach((name, prefix) -> require(name.equals(kind) || !analysis.hasNonNull(prefix + "TrialFingerprint")
        && !analysis.hasNonNull(prefix + "PublicationFingerprint"), "GRAPH_PLAN_NOT_VALID"));
    if (scenarios.containsKey(kind)) {
      require("PARTIAL".equals(draft.snapshot().analysisState())
          && analysis.hasNonNull(scenarios.get(kind) + "TrialFingerprint")
          && bearer != null && workbench.isPresent(), "GRAPH_PLAN_NOT_VALID");
      var checked = workbench.orElseThrow().recheckScenarioTrial(bearer, actor, graph.graphId(),
          new Revision(graph.graphRevision()), draft.snapshot());
      var raw = new String(TrialPackages.read(root.resolve(file(actor, graph)), GraphDocuments.MAX_BYTES), UTF_8);
      return ScenarioTrialBundle.prepare(actor, graph, draft.snapshot(), checked, preparation, raw);
    }
    ScenarioWindowSource.Checked window = null;
    if (draft.snapshot().analysisState().equals("PARTIAL")
        && analysis.hasNonNull("scenarioTrialFingerprint")) {
      require(bearer != null && workbench.isPresent(), "GRAPH_PLAN_NOT_VALID");
      window = workbench.orElseThrow().recheckScenarioTrial(bearer, actor, graph.graphId(),
          new Revision(graph.graphRevision()), draft.snapshot());
    } else if (!draft.snapshot().analysisState().equals("VALID")) {
      // 旧运行宿主只允许重新审定阶段形状差异，其他阻断不能被忽略。
      var issues = analysis.path("diagnostics");
      require(issues.isArray() && !issues.isEmpty() && issues.valueStream().allMatch(issue ->
          "STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED".equals(issue.path("code").asString(""))), "GRAPH_PLAN_NOT_VALID");
    }
    var path = root.resolve(file(actor, graph));
    var raw = new String(TrialPackages.read(path, GraphDocuments.MAX_BYTES), UTF_8);
    // 保留旧版完整目录。新窗口只读取固定主体和图修订名下的脚本及容量，失败不回退。
    var bundle = window != null && GraphDocuments.read(raw).has("graphDigest")
        ? WindowTrialBundle.prepare(graph.graphRevision(), draft.snapshot(), window,
            GraphDocuments.decode(raw, WindowTrialBundle.Inputs.class))
        : GraphDocuments.decode(raw, Bundle.class);
    var layout = LogicalPartitionPlan.read(new PackageDigest(bundle.partitionDigest()), bundle.partitions());
    var proofs = new HashMap<Identity, Proof>();
    bundle.proofs().forEach((node, p) -> proofs.put(new Identity(node), Proof.capture(p.discovery(), p.discovered(),
        p.resolution(), p.resolved())));
    var space = new Identity(actor.spaceId());
    var relations = new HashMap<PackageDigest, BindingSnapshot>();
    if (bundle.bindingJson() != null) {
      var group = new Identity(bundle.groupId());
      var ref = new AssetBindingSnapshot.SnapshotRef(space, group, new Revision(bundle.bindingRevision()),
          new PackageDigest(bundle.bindingDigest()));
      var binding = new AssetBindingSnapshotJsonCodec().readAny(bundle.bindingJson(), ref,
          new AssetBindingSnapshot.ReadScope(space, Set.of(group)));
      relations.put(ref.contentDigest(), binding);
    }
    var assets = new Assets(new AssetResourceRef.ReadScope(space, Set.of()), Map.of(), relations);
    var snapshot = draft.snapshot();
    var execution = assemble(snapshot, graph, proofs, layout.request(), bundle.source());
    if (window != null) window.verify(execution, relations.values().stream().findFirst().orElse(null));
    var held = preparation.verifyTrial(actor, graph.graphId(), new Revision(graph.graphRevision()), execution);
    for (var node : execution.nodes()) {
      var resolved = node.resolved();
      var operation = proofs.get(resolved.nodeId()).response().basis().catalogOperation();
      require(held.stream().anyMatch(ref -> ref.digest().equals(resolved.packageDigest().value())
          && ref.operatorType().equals(resolved.operatorType()) && ref.catalogOperationId().equals(operation.value())
          && Long.toString(ref.generation()).equals(node.catalogGeneration().value())), "TRIAL_CATALOG_MISMATCH");
    }
    var plan = TrialPlan.compile(graph, execution, bundle.snapshotId(), proofs, layout, assets);

    new Revision(bundle.targetRevision());
    var impact = plan.impact(PackageDigest.ofBytes(snapshot.editorStateJson().getBytes(UTF_8)).value(),
        PackageDigest.ofBytes(snapshot.title().getBytes(UTF_8)).value(), bundle.targetRevision());
    return new Candidate(plan, impact, List.copyOf(bundle.scripts()));
  }

  /** 从原图逐边装配有限、有序的试算链。旧版正式五阶段宿主不接受此形状，不能借其运行许可。 */
  private static ExecutionPlan assemble(PreparedGraphSnapshot snapshot, GraphRef graph, Map<Identity, Proof> proofs,
      PartitionPlanner.Request layout, Connector source) {
    var draft = GraphDocuments.input("trial", graph.graphRevision(), snapshot.title(), snapshot.graphJson(),
        snapshot.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(draft.graph());
    require(topology.issues().isEmpty() && topology.order().size() == 3 && topology.edges().size() == 2
        && layout.stages().size() == 3 && layout.exchanges().size() == 2 && source != null, "TRIAL_CHAIN_REQUIRED");
    var nodes = new ArrayList<NodeSpec>();
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var configs = new ConfigurationJsonCodec();
    for (var name : topology.order()) {
      var id = new Identity(name);
      var proof = proofs.get(id);
      require(proof != null, "PACKAGE_PROOF_REQUIRED");
      var pin = PackagePlanningWire.request(proof.resolutionJson()).node();
      var original = draft.graph().nodes().stream().filter(n -> n.nodeId().equals(name)).findFirst().orElseThrow();
      require(original.configJson().equals(configs.canonicalize(pin.configJson()).json()), "TRIAL_CONFIG_MISMATCH");
      var node = proof.response().resolved();
      var role = nodes.isEmpty() ? Role.SOURCE : Role.OPERATOR;
      var resources = new HashMap<Identity, ResourceSnapshot>();
      node.fixedDependencies().keySet().forEach(key -> resources.put(key, pin.context().resources().get(key)));
      nodes.add(new NodeSpec(node, pin.catalogGeneration(), proof.response().basis().validationAttempt(), role,
          role == Role.SOURCE ? source : null, PlanningFingerprint.of("node-resource-context-v1", pin.context()), resources));
      var stage = layout.stages().get(stages.size()).stageId();
      var inputs = new ArrayList<PortMapping>();
      var outputs = new ArrayList<PortMapping>();
      for (var link : topology.edges()) {
        var edge = new Identity(link.edgeId());
        if (link.from().nodeId().equals(name)) {
          var port = new Identity(link.from().portId());
          outputs.add(new PortMapping(port, new PortRef(id, port), edge));
        }
        if (!link.to().nodeId().equals(name)) continue;
        var from = new PortRef(new Identity(link.from().nodeId()), new Identity(link.from().portId()));
        var to = new PortRef(id, new Identity(link.to().portId()));
        inputs.add(new PortMapping(to.portId(), to, edge));
        var previous = nodes.get(nodes.size() - 2).resolved();
        var route = layout.exchanges().stream().filter(e -> e.toStage().equals(stage)).findFirst()
            .orElseThrow(() -> new GraphException("TRIAL_CHAIN_REQUIRED", 409));
        require(previous.nodeId().equals(from.nodeId()), "TRIAL_CHAIN_REQUIRED");
        var spec = new EdgeSpec(edge, from, to, previous.outputContracts().get(from.portId().value()));
        exchanges.add(new ExchangeSpec(route.exchangeId(), spec, route.fromStage(), stage, from.portId(), to.portId(),
            route.links().isEmpty() ? Mode.FORWARD : Mode.KEY_BY, node.requirements().partition(),
            node.requirements().orderingProfile()));
      }
      stages.add(new StageSpec(stage, List.of(id), role, node.requirements(), inputs, outputs, List.of()));
    }
    var digest = PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8));
    var basis = PlanningFingerprint.of("trial-resolutions", topology.order().stream().map(id ->
        proofs.get(new Identity(id)).response().discoveryDigest()).toList());
    require(layout.planFingerprint().equals(PlanningFingerprint.of("trial-plan", List.of(digest, basis,
        source.profile(), source.descriptorDigest()))), "TRIAL_LAYOUT_MISMATCH");
    return new ExecutionPlan(new Identity("isolated-ordered-v1"), digest, basis, layout.planFingerprint(),
        nodes, stages, exchanges, draft.terminals());
  }

  /** 带旁路的报告只对仍获准的原修订和目录有效。原号查证只复核证据，绝不再次执行回调。 */
  void recheckDelivery(String bearer, GraphActor actor, IsolatedTrials.Evidence evidence) {
    if (evidence.impact().alarm().isEmpty()) return;
    var trial = evidence.report().trial();
    var ref = trial.plan().graph();
    var saved = drafts.snapshot(actor, ref.graphId(), new Revision(ref.graphRevision()));
    if (!GraphDocuments.read(saved.graphJson()).has("alarmDelivery")) return;

    try {
      var candidate = current(bearer, actor, ref);
      require(candidate.plan().ref().equals(trial.plan()), "TRIAL_PLAN_MISMATCH");
      var script = candidate.script(trial);
      require(PackageDigest.ofBytes(GraphDocuments.write(script).getBytes(UTF_8)).value().equals(evidence.scriptDigest()),
          "TRIAL_SCRIPT_CHANGED");
    } catch (IOException unreadable) {
      throw new GraphException("TRIAL_UNAVAILABLE", 503);
    }
  }

  TrialReplay.Result execute(TrialPlan plan, TrialReplay.Script script) throws IOException {
    try (var packages = new TrialPackages()) {
      var factories = new ArrayList<OperatorFactory>();
      for (var spec : plan.chain().subList(plan.binding() == null ? 1 : 0, plan.chain().size())) {
        var node = spec.resolved();
        factories.add(packages.load(root, node.packageDigest(), node.operatorType()));
      }
      try {
        if (plan.power()) {
          try (var replay = new PowerTrialReplay(plan, factories)) {
            return replay.replay(script);
          }
        }
        if (plan.meter()) {
          try (var replay = new MeterTrialReplay(plan, factories)) {
            return replay.replay(script);
          }
        }
        if (plan.binding() instanceof AssetBindingSnapshot) {
          try (var replay = new AlarmTrialReplay(plan, factories)) {
            return replay.replay(script);
          }
        }
        try (var replay = new TrialReplay(plan, factories)) {
          return replay.replay(script);
        }
      } catch (IllegalStateException failure) {
        if ("MANAGED_STATE_BYTES_EXCEEDED".equals(failure.getMessage()))
          throw new GraphException("TRIAL_STATE_LIMIT", 413);
        throw failure;
      }
    }
  }
}
