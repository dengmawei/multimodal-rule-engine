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
      ScenarioWindowSource.Checked checked, GraphRunPreparation preparation, String raw) {
    var input = GraphDocuments.decode(raw, Inputs.class);
    var digest = PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8));
    var kind = GraphDocuments.read(draft.editorStateJson()).at("/scenarioPlan/selection/kind").asString("");
    boolean meter = "METER".equals(kind), power = "POWER".equals(kind);
    require(power || meter || "ALARM".equals(kind), "TRIAL_CHAIN_REQUIRED");
    var snapshot = checked.snapshot;
    if (power ? !(snapshot instanceof MultiRoleSnapshot) : !(snapshot instanceof AssetBindingSnapshot))
      throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
    var single = snapshot instanceof AssetBindingSnapshot asset ? asset : null;
    var members = power ? List.copyOf(((MultiRoleSnapshot) snapshot).content().members().keySet()) : single.members();
    var ref = snapshot.ref();
    require(digest.value().equals(input.graphDigest()) && ref.contentDigest().value().equals(input.snapshotDigest())
        && input.scripts() != null && !input.scripts().isEmpty(), "TRIAL_LAYOUT_MISMATCH");
    require(meter ? input.validMillis() == null && input.scopeDigest() != null && input.calendarDigest() != null
        : input.validMillis() != null && input.validMillis() > 0 && input.scopeDigest() == null
          && input.calendarDigest() == null, "TRIAL_LAYOUT_MISMATCH");
    require(!members.isEmpty() && members.size() <= 16, "TRIAL_KEY_LIMIT");
    new Revision(input.targetRevision());
    var original = GraphDocuments.input("trial", graph.graphRevision(), draft.title(), draft.graphJson(),
        draft.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(original.graph());
    var ids = power ? PowerPlan.IDS : meter ? MeterPlan.IDS : AlarmPlan.IDS;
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

    // 保留原图终点参与同版校验。功率 HTTP 引用只属于计划，不给隔离回放任何交付或提交能力。
    ExecutionPlan execution;
    if (power) {
      require(original.terminals().size() == 1, "TRIAL_CHAIN_REQUIRED");
      var receipt = original.terminals().get(0).receipt();
      require(input.targetRevision().equals(receipt == null ? "0" : receipt.bindingRevision().value()),
          "TRIAL_TARGET_MISMATCH");
      execution = PowerPlan.power(digest, nodes, receipt);
      var ttl = (PublicValue.DecimalValue) nodes.get(1).resolved().canonicalConfig().value().values().get("validForMillis");
      require(ttl.value().longValueExact() == input.validMillis(), "TRIAL_CLOCK_MISMATCH");
    } else if (meter) {
      execution = MeterPlan.meter(digest, nodes);
    } else {
      // 旁路已随原图摘要和在线目录复核，脚本不得另选版本。无旁路的历史目录沿用原约定。
      var delivery = original.alarmDelivery();
      if (delivery != null)
        require(input.targetRevision().equals(delivery.bindingRevision().value()), "TRIAL_TARGET_MISMATCH");
      execution = AlarmPlan.alarm(digest, nodes, delivery);
    }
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
    var target = new Target(power ? TrialPlan.CAPS : meter ? METER_CAPS : ALARM_CAPS, formats,
        Set.of(new Identity("default")), Map.of(), Set.of(), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, input.partitionBytes(), input.partitionTimers(),
        input.memberBytes(), input.memberTimers());
    PlanView compiled = power ? PowerChannel.compile(execution, snapshot, receipts, target, capacity)
        : meter ? new MeterAdmission(receipts).compile(execution, single, MeterChannel.profile(target), capacity)
        : execution.alarmDelivery() != null
            ? new AlarmAdmission(receipts).compileIsolated(execution, single, AlarmChannel.strict(target), capacity)
        : new AlarmAdmission(receipts).compile(execution, single, AlarmChannel.strict(target), capacity);

    // 单独签发隔离计划，绑定整份目录原文。拿到计划后即使同名脚本被替换也必须重新核验。
    var domain = power ? "isolated-power-trial-v1" : meter ? "isolated-meter-trial-v1"
        : execution.alarmDelivery() == null ? "isolated-alarm-trial-v1" : "isolated-alarm-delivery-trial-v1";
    var fingerprint = PlanningFingerprint.of(domain, List.of(graph.spaceId(), graph.graphId(),
        graph.graphRevision(), compiled.fingerprint(), ref.groupId(), ref.revision(), ref.contentDigest(),
        PackageDigest.ofBytes(raw.getBytes(UTF_8))));
    var planRef = new PlanRef(graph, fingerprint.value(), nodes.get(nodes.size() - 1).resolved().packageDigest().value(),
        ref.contentDigest().value());
    var keys = meter ? members.stream().map(id -> single.bindings().get(id).businessPointId()).toList() : members;
    require(Set.copyOf(keys).size() == members.size(), "TRIAL_SOURCE_MISMATCH");
    var plan = new TrialPlan(compiled, planRef, false, true, ref.groupId(), Set.copyOf(keys),
        List.copyOf(nodes), snapshot, meter ? 0 : input.validMillis());
    var impact = plan.impact(PackageDigest.ofBytes(draft.editorStateJson().getBytes(UTF_8)).value(),
        PackageDigest.ofBytes(draft.title().getBytes(UTF_8)).value(), input.targetRevision());
    return new TrialCatalog.Candidate(plan, impact, List.copyOf(input.scripts()));
  }
}
