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
final class ScenarioTrialBundle {
  static final Set<String> ALARM_CAPS = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", "STAGE_EXCHANGE_TIME_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP");
  static final Set<String> METER_CAPS = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", "STAGE_EXCHANGE_TIME_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP");

  record Inputs(String graphDigest, String snapshotDigest, Long validMillis, String scopeDigest,
                String calendarDigest, String targetRevision,
                long partitionBytes, int partitionTimers, long memberBytes, int memberTimers,
                List<TrialReplay.Script> scripts) {}

  static TrialCatalog.Candidate prepare(GraphActor actor, GraphRef graph, PreparedGraphSnapshot draft,
      ScenarioWindowSource.Checked checked, GraphRunPreparation preparation, String raw, boolean meter) {
    var input = GraphDocuments.decode(raw, Inputs.class);
    var digest = PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8));
    if (!(checked.snapshot instanceof AssetBindingSnapshot snapshot))
      throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
    var ref = snapshot.ref();
    require(digest.value().equals(input.graphDigest()) && ref.contentDigest().value().equals(input.snapshotDigest())
        && input.scripts() != null && !input.scripts().isEmpty(), "TRIAL_LAYOUT_MISMATCH");
    require(meter ? input.validMillis() == null && input.scopeDigest() != null && input.calendarDigest() != null
        : input.validMillis() != null && input.validMillis() > 0 && input.scopeDigest() == null
          && input.calendarDigest() == null, "TRIAL_LAYOUT_MISMATCH");
    require(snapshot.members().size() <= 16, "TRIAL_KEY_LIMIT");
    new Revision(input.targetRevision());
    var original = GraphDocuments.input("trial", graph.graphRevision(), draft.title(), draft.graphJson(),
        draft.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(original.graph());
    var ids = meter ? MeterPlan.IDS : AlarmPlan.IDS;
    require(topology.issues().isEmpty() && topology.order().size() == ids.size()
        && (meter ? Set.copyOf(topology.order()).equals(Set.copyOf(ids)) : topology.order().equals(ids))
        && checked.receipts.keySet().equals(Set.copyOf(ids)), "TRIAL_CHAIN_REQUIRED");

    var nodes = new ArrayList<NodeSpec>();
    var receipts = new HashMap<String, SamplingAdmission.Receipt>();
    var configs = new ConfigurationJsonCodec();
    for (var name : ids) {
      var rawPair = checked.receipts.get(name);
      var pair = new SamplingAdmission.Receipt(rawPair.discovery(), rawPair.discovered(),
          rawPair.resolution(), rawPair.resolved());
      receipts.put(name, pair);
      var proof = pair.proof();
      var pin = PackagePlanningWire.request(proof.resolutionJson()).node();
      var declared = original.graph().nodes().stream().filter(n -> name.equals(n.nodeId())).findFirst().orElseThrow();
      var resources = pin.context().resources();
      require(declared.configJson().equals(configs.canonicalize(pin.configJson()).json())
          && (meter ? resources.keySet().equals(proof.response().resolved().fixedDependencies().keySet())
              : resources.isEmpty()), "TRIAL_CONFIG_MISMATCH");
      var source = name.equals("source");
      nodes.add(new NodeSpec(proof.response().resolved(), pin.catalogGeneration(),
          proof.response().basis().validationAttempt(), source ? Role.SOURCE : Role.OPERATOR,
          source ? checked.connector() : null, PlanningFingerprint.of("node-resource-context-v1", pin.context()), resources));
    }

    // 原图必须逐边对应，班日均从差值原件分流，审计终端不能缺失。此处不申请发布、运行或写出权限。
    var execution = meter ? MeterPlan.meter(digest, nodes) : AlarmPlan.alarm(digest, nodes);
    if (meter) {
      var scope = nodes.get(1).resourceSnapshots();
      var calendar = nodes.get(2).resourceSnapshots().values().stream()
          .filter(r -> !scope.containsKey(r.resourceId())).findFirst().orElseThrow();
      require(input.scopeDigest().equals(scope.values().iterator().next().contentDigest().value())
          && input.calendarDigest().equals(calendar.contentDigest().value()), "TRIAL_LAYOUT_MISMATCH");
    }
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
    var target = new Target(meter ? METER_CAPS : ALARM_CAPS, formats, Set.of(new Identity("default")), Map.of(), Set.of(), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, input.partitionBytes(), input.partitionTimers(),
        input.memberBytes(), input.memberTimers());
    var compiled = meter
        ? new MeterAdmission(receipts).compile(execution, snapshot, MeterChannel.profile(target), capacity)
        : new AlarmAdmission(receipts).compile(execution, snapshot, AlarmChannel.strict(target), capacity);

    // 单独签发隔离计划，绑定整份目录原文。拿到计划后即使同名脚本被替换也必须重新核验。
    var domain = meter ? "isolated-meter-trial-v1" : "isolated-alarm-trial-v1";
    var fingerprint = PlanningFingerprint.of(domain, List.of(graph.spaceId(), graph.graphId(),
        graph.graphRevision(), compiled.fingerprint(), ref.groupId(), ref.revision(), ref.contentDigest(),
        PackageDigest.ofBytes(raw.getBytes(UTF_8))));
    var planRef = new PlanRef(graph, fingerprint.value(), nodes.get(nodes.size() - 1).resolved().packageDigest().value(),
        ref.contentDigest().value());
    var keys = meter ? snapshot.members().stream().map(id -> snapshot.bindings().get(id).businessPointId()).toList()
        : snapshot.members();
    require(Set.copyOf(keys).size() == snapshot.members().size(), "TRIAL_SOURCE_MISMATCH");
    var plan = new TrialPlan(compiled, planRef, false, true, ref.groupId(), Set.copyOf(keys),
        List.copyOf(nodes), snapshot, meter ? 0 : input.validMillis());
    var impact = plan.impact(PackageDigest.ofBytes(draft.editorStateJson().getBytes(UTF_8)).value(),
        PackageDigest.ofBytes(draft.title().getBytes(UTF_8)).value(), input.targetRevision());
    return new TrialCatalog.Candidate(plan, impact, List.copyOf(input.scripts()));
  }
}
