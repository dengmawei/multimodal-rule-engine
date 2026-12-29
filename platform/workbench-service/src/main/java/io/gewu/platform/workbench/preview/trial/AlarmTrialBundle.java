package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.StateDescriptor;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 脚本和容量来自当前主体的只读目录。节点、原始边、包回执和成员只能由同一修订的在线复核给出。 */
final class AlarmTrialBundle {
  static final Set<String> CAPS = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", "STAGE_EXCHANGE_TIME_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP");

  record Inputs(String graphDigest, String snapshotDigest, long validMillis, String targetRevision,
                long partitionBytes, int partitionTimers, long memberBytes, int memberTimers,
                List<TrialReplay.Script> scripts) {}

  static TrialCatalog.Candidate prepare(GraphActor actor, GraphRef graph, PreparedGraphSnapshot draft,
      ScenarioWindowSource.Checked checked, GraphRunPreparation preparation, String raw) {
    var input = GraphDocuments.decode(raw, Inputs.class);
    var digest = PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8));
    if (!(checked.snapshot instanceof AssetBindingSnapshot snapshot))
      throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
    var ref = snapshot.ref();
    require(input.graphDigest().equals(digest.value()) && input.snapshotDigest().equals(ref.contentDigest().value())
        && input.validMillis() > 0 && !input.scripts().isEmpty(), "TRIAL_LAYOUT_MISMATCH");
    require(snapshot.members().size() <= 16, "TRIAL_KEY_LIMIT");
    new Revision(input.targetRevision());
    var original = GraphDocuments.input("trial", graph.graphRevision(), draft.title(), draft.graphJson(),
        draft.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(original.graph());
    require(topology.issues().isEmpty() && topology.order().equals(AlarmPlan.IDS)
        && checked.receipts.keySet().equals(Set.copyOf(AlarmPlan.IDS)), "TRIAL_CHAIN_REQUIRED");

    var nodes = new ArrayList<NodeSpec>();
    var receipts = new HashMap<String, SamplingAdmission.Receipt>();
    var configs = new ConfigurationJsonCodec();
    for (var name : AlarmPlan.IDS) {
      var rawPair = checked.receipts.get(name);
      var pair = new SamplingAdmission.Receipt(rawPair.discovery(), rawPair.discovered(),
          rawPair.resolution(), rawPair.resolved());
      receipts.put(name, pair);
      var proof = pair.proof();
      var pin = PackagePlanningWire.request(proof.resolutionJson()).node();
      var declared = original.graph().nodes().stream().filter(n -> name.equals(n.nodeId())).findFirst().orElseThrow();
      require(declared.configJson().equals(configs.canonicalize(pin.configJson()).json())
          && pin.context().resources().isEmpty(), "TRIAL_CONFIG_MISMATCH");
      var source = name.equals("source");
      nodes.add(new NodeSpec(proof.response().resolved(), pin.catalogGeneration(),
          proof.response().basis().validationAttempt(), source ? Role.SOURCE : Role.OPERATOR,
          source ? checked.connector() : null, PlanningFingerprint.of("node-resource-context-v1", pin.context()), Map.of()));
    }

    // 沿用五节点结构和逐包准入，原图必须逐边对应并且仅有 count.out 审计终端。此处不申请发布、运行或写出权限。
    var execution = AlarmPlan.alarm(digest, nodes);
    checked.verify(execution, snapshot);
    var held = preparation.verifyTrial(actor, graph.graphId(), new Revision(graph.graphRevision()), execution);
    for (var node : nodes) {
      var resolved = node.resolved();
      var basis = receipts.get(resolved.nodeId().value()).proof().response().basis();
      require(held.stream().anyMatch(r -> r.digest().equals(resolved.packageDigest().value())
          && r.operatorType().equals(resolved.operatorType()) && r.catalogOperationId().equals(basis.catalogOperation().value())
          && r.validationAttemptId().equals(basis.validationAttempt().value())
          && Long.toString(r.generation()).equals(node.catalogGeneration().value())), "TRIAL_CATALOG_MISMATCH");
    }

    var codec = new Identity("public-value-json");
    var version = new Revision("1");
    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, codec, version),
        new Format(StateDescriptor.Kind.MAP, codec, version));
    var target = AlarmChannel.strict(new Target(CAPS, formats, Set.of(new Identity("default")), Map.of(), Set.of(), true));
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, input.partitionBytes(), input.partitionTimers(),
        input.memberBytes(), input.memberTimers());
    var compiled = new AlarmAdmission(receipts).compile(execution, snapshot, target, capacity);

    // 单独签发隔离计划，绑定整份目录原文。拿到计划后即使同名脚本被替换也必须重新核验。
    var fingerprint = PlanningFingerprint.of("isolated-alarm-trial-v1", List.of(graph.spaceId(), graph.graphId(),
        graph.graphRevision(), compiled.fingerprint(), ref.groupId(), ref.revision(), ref.contentDigest(),
        PackageDigest.ofBytes(raw.getBytes(UTF_8))));
    var planRef = new PlanRef(graph, fingerprint.value(), nodes.get(4).resolved().packageDigest().value(),
        ref.contentDigest().value());
    var plan = new TrialPlan(compiled, planRef, false, true, ref.groupId(), Set.copyOf(snapshot.members()),
        List.copyOf(nodes), snapshot, input.validMillis());
    var impact = plan.impact(PackageDigest.ofBytes(draft.editorStateJson().getBytes(UTF_8)).value(),
        PackageDigest.ofBytes(draft.title().getBytes(UTF_8)).value(), input.targetRevision());
    return new TrialCatalog.Candidate(plan, impact, List.copyOf(input.scripts()));
  }
}
