package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionPlanVerifier;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.application.StagePlanner.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class StagePlannerTest {
  @Test void scopeAndRevisionConstrainTheReadOnlyDimensionProvider() {
    String document = """
        {"profile":"lookup","ordering":["ordered"],"time":["event-time"],"publication":["append"],
         "resourceClasses":["default"],"exchange":{"FORWARD":["ordered"]},"asyncModes":["NONE","STRICT"],
         "bindings":[{"spaceId":"factory-a","packageDigest":"DIGEST","configJson":"{}","role":"OPERATOR"}],
         "lookupProviders":[{"spaceId":"factory-a","dimensionRevision":"asset-2026-12"}]}
        """.replace("DIGEST", MATERIAL.value());
    var profile = new GraphPlanningProfile(GraphDocuments.decode(document, GraphPlanningProfile.Settings.class));
    var resource = profile.context(id("factory-a")).resources().get(id("device-area"));
    assertEquals(ResourceSnapshot.Kind.EXTERNAL_RESOURCE, resource.kind());
    assertEquals(Set.of("read"), resource.permittedActions());
    assertEquals(new PublicValue.TextValue("asset-2026-12"), resource.description().values().get("dimensionRevision"));
    assertTrue(profile.context(id("factory-b")).resources().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> new GraphPlanningProfile(GraphDocuments.decode(
        document.replace("asset-2026-12", "../other"), GraphPlanningProfile.Settings.class)));
    assertThrows(IllegalArgumentException.class, () -> new GraphPlanningProfile(GraphDocuments.decode(
        document.replace("\"NONE\",\"STRICT\"", "\"NONE\""), GraphPlanningProfile.Settings.class)));
  }

  @Test void strictBusinessRequestsCannotOriginateFromSourceOrSink() {
    for (String connector : List.of("source", "sink")) {
      var graph = line();
      var node = graph.resolved.get(connector);
      var demand = node.requirements();
      graph.updateNode(connector, new NodeRequirements(demand.partition(), demand.time(),
          demand.orderingProfile(), NodeRequirements.AsyncMode.STRICT, demand.outputChanges(),
          demand.publicationProfile(), demand.resourceClass()), node.stateDescriptors());

      var rejected = graph.plan();
      assertNull(rejected.plan(), connector);
      assertTrue(rejected.issues().stream().anyMatch(issue ->
          issue.code().equals("STRICT_ASYNC_OPERATOR_REQUIRED")), connector);
    }
  }

  private static final PackageDigest MATERIAL = PackageDigest.ofBytes(new byte[]{1});
  private static final GraphPackageBinding PACKAGE = new GraphPackageBinding(MATERIAL.value(),"test.temperature",3);
  private static final NodeRequirements.Partition UNKEYED = new NodeRequirements.Partition(null,null);
  private static final NodeRequirements.Partition GROUP = new NodeRequirements.Partition(id("group"),
      new EventContract.KeySemantics("group",List.of("groupId"),id("key")));
  private static final EventContract RECORD = event("device","entityKey", Map.of("groupId",
      new EventContract.Field(ValueType.Primitive.STRING,true,null,null)));
  private static final EventContract GROUP_RECORD = event("group","groupId",Map.of());
  private static final Capabilities CAPS = new Capabilities(id("fixture-v1"),Set.of(id("ordered"),id("unordered")),
      Set.of(id("event-time")),Set.of(id("append")),Set.of(id("default")),
      Set.of(NodeRequirements.AsyncMode.NONE,NodeRequirements.AsyncMode.STRICT),
      Set.of(new StateFormat(StateDescriptor.Kind.VALUE,id("state"),new Revision("1"))),
      Set.of(EventContract.ChangeMode.APPEND),Map.of(Mode.FORWARD,Set.of(id("ordered")),
          Mode.KEY_BY,Set.of(id("ordered")),Mode.REBALANCE,Set.of(id("unordered"))),Set.of(TerminalMode.DISCARD_AUDITED),
      Set.of(id("connector")),Set.of(id("key")),false);

  @Test void fusesOnlyAnEligibleLinearChainAndPreservesEveryMappedEdge() {
    var chain = line();
    var result = chain.plan();
    assertTrue(result.issues().isEmpty(), result.issues().toString());
    var plan = result.plan();
    assertEquals(List.of(List.of(id("source")),List.of(id("a"),id("b")),List.of(id("sink"))),
        plan.stages().stream().map(StageSpec::nodeIds).toList());
    assertEquals(List.of(id("middle")),plan.stages().get(1).internalEdges().stream().map(EdgeSpec::edgeId).toList());
    assertEquals(Set.of(id("first"),id("last")),Set.copyOf(plan.exchanges().stream().map(e -> e.edge().edgeId()).toList()));
    for (var exchange : plan.exchanges()) {
      assertEquals(Mode.FORWARD,exchange.mode());
      assertEquals(exchange.edge().edgeId(),exchange.outputStagePort());
      assertEquals(exchange.edge().edgeId(),exchange.inputStagePort());
    }
  }

  @Test void repartitionsOnAProvableGroupFieldAndSeparatesManagedState() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    flow.add("aggregate",Role.OPERATOR,GROUP,GROUP_RECORD,true,true,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,false,"{}");
    flow.connect("switch","source","aggregate");
    flow.connect("delivery","aggregate","sink");
    var plan = flow.plan().plan();
    assertNotNull(plan);
    assertEquals(3,plan.stages().size());
    var routed = plan.exchanges().stream().filter(exchange -> exchange.edge().edgeId().equals(id("switch"))).findFirst().orElseThrow();
    assertEquals(Mode.KEY_BY,routed.mode());
    assertEquals(GROUP,routed.targetPartition());
    assertEquals(RECORD,routed.edge().contract());
  }

  @Test void refusesAGroupKeyWithOnlyOptionalEvidenceAndRefusesAnUnresolvedGraph() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,event("device","entityKey",Map.of("groupId",
        new EventContract.Field(ValueType.Primitive.STRING,false,null,null))),false,false,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,false,"{}");
    flow.connect("switch","source","sink");
    assertNull(flow.plan().plan());
    assertTrue(flow.plan().issues().stream().anyMatch(issue -> issue.code().equals("PARTITION_KEY_UNAVAILABLE")));
    flow.edgeContracts.clear();
    assertNull(flow.plan().plan());
    assertTrue(flow.plan().issues().stream().anyMatch(issue -> issue.code().equals("PLAN_EDGE_PROOF_MISSING")));
  }

  @Test void graphOrderDoesNotMoveStageIdsButBusinessConfigurationChangesThePlan() {
    var initial = line();
    var plan = initial.plan().plan();
    Collections.reverse(initial.nodes);
    Collections.reverse(initial.edges);
    assertEquals(plan,initial.plan().plan());
    var modified = line();
    modified.replace("a",Role.OPERATOR,UNKEYED,RECORD,true,false,"{\"threshold\":1}");
    var changed = modified.plan().plan();
    assertEquals(plan.stages().stream().map(StageSpec::stageId).toList(),changed.stages().stream().map(StageSpec::stageId).toList());
    assertNotEquals(plan.graphFingerprint(),changed.graphFingerprint());
    assertNotEquals(plan.planFingerprint(),changed.planFingerprint());
  }

  @Test void freezesTypedContractsAndRejectsPayloadOrTopologyDrift() {
    var graph = line();
    graph.replace("a",Role.OPERATOR,UNKEYED,RECORD,true,false,"{\"threshold\":9223372036854775807,\"factor\":0.1234567890123456789}");
    var plan = graph.plan().plan();
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertEquals(plan,ExecutionPlanCodec.read(frozen));
    assertEquals(frozen,ExecutionPlanCodec.freeze(ExecutionPlanCodec.read(frozen)));
    var damaged = frozen.payload().replace("middle","missing");
    assertNotEquals(frozen.payload(),damaged);
    assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(frozen.digest(),damaged)));
    var orphan = new ExecutionPlan(plan.rules(),plan.graphFingerprint(),plan.planningInputFingerprint(),plan.planFingerprint(),
        plan.nodes(),plan.stages(),List.of(),plan.terminals());
    assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.freeze(orphan));
  }

  @Test void reusesOnlyAnExactlyValidatedFrozenPlanAndEvictsOldPlans() {
    var graph = line();
    graph.replace("a", Role.OPERATOR, UNKEYED, RECORD, true, false, "{\"threshold\":10000}");
    var frozen = ExecutionPlanCodec.freeze(graph.plan().plan());
    var validated = ExecutionPlanCodec.read(frozen);
    var databaseCopy = new String(frozen.payload().toCharArray());
    assertSame(validated, ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(frozen.digest(), databaseCopy)));
    assertSame(frozen, ExecutionPlanCodec.fromStored(frozen.digest(), databaseCopy));

    var noncanonical = " " + frozen.payload();
    assertEquals("PLAN_PAYLOAD_DIGEST_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.fromStored(frozen.digest(), noncanonical)).getMessage());
    var altered = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(noncanonical.getBytes(StandardCharsets.UTF_8)), noncanonical);
    assertEquals("PLAN_PAYLOAD_NOT_CANONICAL", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(altered)).getMessage());
    assertSame(validated, ExecutionPlanCodec.read(frozen));

    for (int threshold = 10_001; threshold <= 10_024; threshold++) {
      graph.replace("a", Role.OPERATOR, UNKEYED, RECORD, true, false, "{\"threshold\":" + threshold + "}");
      ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(graph.plan().plan()));
    }
    var readAfterEviction = ExecutionPlanCodec.read(frozen);
    assertNotSame(validated, readAfterEviction);
    assertEquals(validated, readAfterEviction);
  }

  @Test void legacyFrozenPlanRetainsItsPreTimeProfileBytes() {
    var frozen = ExecutionPlanCodec.freeze(line().plan().plan());
    assertEquals("sha256:fc144efeb8fb55ae6e5b699a0ed424adcec2326b0dc95f9a721cc596332e27ab",
        frozen.digest().value());
    assertEquals(frozen, ExecutionPlanCodec.freeze(ExecutionPlanCodec.read(frozen)));
    assertEquals("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(frozen, "execution-plan-storage-v1", "execution-plan-storage-point-time-v1")))
        .getMessage());
  }

  @Test void sampleReadinessChecksDeploymentCapabilitiesInsteadOfThePlannerStatus() {
    var graph = line();
    var plan = graph.plan().plan();
    var connectors = Set.of(new Connector(id("connector"),MATERIAL));
    var profile = new SamplePlanAdmission.Profile(connectors,connectors,Set.of(id("event-time")),
        Set.of(id("ordered")),Set.of(id("append")),Set.of(id("default")));
    assertDoesNotThrow(() -> SamplePlanAdmission.verify(plan,profile));
    var wrongTarget = new SamplePlanAdmission.Profile(connectors,
        Set.of(new Connector(id("connector"),PackageDigest.ofBytes(new byte[]{2}))),Set.of(id("event-time")),
        Set.of(id("ordered")),Set.of(id("append")),Set.of(id("default")));
    assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verify(plan,wrongTarget));
    var old=graph.resolved.get("a").requirements();
    graph.updateNode("a",new NodeRequirements(old.partition(),old.time(),old.orderingProfile(),
        NodeRequirements.AsyncMode.STRICT,old.outputChanges(),old.publicationProfile(),old.resourceClass()),List.of());
    var async=graph.plan().plan();
    assertNotNull(async);
    assertEquals("SAMPLE_NODE_CAPABILITY_UNSUPPORTED",
        assertThrows(IllegalArgumentException.class,() -> SamplePlanAdmission.verify(async,profile)).getMessage());

    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    flow.add("aggregate",Role.OPERATOR,GROUP,GROUP_RECORD,true,true,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,false,"{}");
    flow.connect("switch","source","aggregate");flow.connect("delivery","aggregate","sink");
    var aggregate = flow.plan().plan();
    assertNotNull(aggregate);
    assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verify(aggregate,profile));
  }

  @Test void requiredTimeAndCoverageCapabilitiesSurvivePlanningAndBlockSampleDeployment() {
    var connectors=Set.of(new Connector(id("connector"),MATERIAL));
    var sample=new SamplePlanAdmission.Profile(connectors,connectors,Set.of(id("event-time")),
        Set.of(id("ordered")),Set.of(id("append")),Set.of(id("default")));
    for (String capability : List.of("WATERMARK_AWARE_V1","BUSINESS_COVERAGE_V1","BOUNDED_FINALIZE_BEFORE_TERMINAL",
        "EVENT_TIME_TIMER_V1","NAMESPACED_VALUE_STATE_V1")) {
      assertEquals(Diagnostic.Phase.DEPLOYMENT, ManifestCapabilityRegistry.stages().get(capability));
      var graph=line();
      var node=graph.resolved.get("a");
      graph.resolved.put("a",new ResolvedNode(node.nodeId(),node.operatorType(),node.packageDigest(),node.canonicalConfig(),
          node.configFingerprint(),node.portShape(),node.outputContracts(),node.stateDescriptors(),node.requirements(),
          node.fixedDependencies(),Set.of(capability),node.diagnostics()));

      // 固定计划保留必需声明，有限样本准入按 Worker 当前能力拒绝。
      var result=graph.plan();
      assertTrue(result.issues().isEmpty(),result.issues().toString());
      var restored=ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(result.plan()));
      var plannedNode=restored.nodes().stream().filter(spec -> spec.resolved().nodeId().equals(id("a"))).findFirst().orElseThrow();
      assertEquals(Set.of(capability),plannedNode.resolved().requiredCapabilities());
      assertEquals("SAMPLE_NODE_CAPABILITY_UNSUPPORTED",
          assertThrows(IllegalArgumentException.class,() -> SamplePlanAdmission.verify(restored,sample),capability).getMessage());
    }

    var upsert=line();
    var node=upsert.resolved.get("a");
    var old=node.requirements();
    var output=node.outputContracts().get("out");
    var changes=Set.of(EventContract.ChangeMode.UPSERT);
    var updated=new EventContract(output.contractId(),output.recordKinds(),output.fields(),output.keySemantics(),
        output.timeSemantics(),new EventContract.ChangeSemantics(changes,List.of("entityKey"),true),output.qualityCodes());
    var requirements=new NodeRequirements(old.partition(),old.time(),old.orderingProfile(),old.asyncMode(),changes,
        old.publicationProfile(),old.resourceClass());
    upsert.resolved.put("a",new ResolvedNode(node.nodeId(),node.operatorType(),node.packageDigest(),node.canonicalConfig(),
        node.configFingerprint(),node.portShape(),Map.of("out",updated),node.stateDescriptors(),requirements,
        node.fixedDependencies(),node.requiredCapabilities(),node.diagnostics()));
    upsert.edgeContracts.put("middle",updated);
    var rejected=upsert.plan();
    assertNull(rejected.plan());
    assertTrue(rejected.issues().stream().anyMatch(issue -> "NODE_EXECUTION_PROFILE_UNSUPPORTED".equals(issue.code())),
        rejected.issues().toString());
  }

  @Test void optionalOutputsNeedAnExplicitTerminalAndConnectorRolesMustBeComplete() {
    var graph = line();
    graph.extraOutput("b");
    assertTrue(graph.plan().issues().stream().anyMatch(issue -> issue.code().equals("TERMINAL_REQUIRED")));
    graph.terminals.add(new TerminalSpec(new PortRef(id("b"),id("error")),TerminalMode.DISCARD_AUDITED));
    var plan = graph.plan().plan();
    assertNotNull(plan);
    assertEquals(4,plan.stages().size());
    assertEquals(graph.terminals,plan.terminals());
    graph.evidence.remove("source");
    assertNull(graph.plan().plan());
    assertTrue(graph.plan().issues().stream().anyMatch(issue -> issue.code().equals("NODE_EXECUTION_EVIDENCE_REQUIRED")));
  }

  @Test void changingAdmittedAsyncDemandsChangesTheFrozenInputAndKeepsTheNodeSeparate() {
    var flow = line();
    var before = flow.plan().plan();
    var node = flow.resolved.get("b");
    var old = node.requirements();
    flow.updateNode("b",new NodeRequirements(old.partition(),old.time(),old.orderingProfile(),
        NodeRequirements.AsyncMode.STRICT,old.outputChanges(),old.publicationProfile(),old.resourceClass()),node.stateDescriptors());
    var after = flow.plan().plan();
    assertNotNull(after);
    assertEquals(4,after.stages().size());
    assertEquals(before.graphFingerprint(),after.graphFingerprint());
    assertNotEquals(before.planningInputFingerprint(),after.planningInputFingerprint());
  }

  @Test void verifiesThatDroppingATerminalDoesNotSilentlyDiscardTheOutput() {
    var flow = line();
    flow.extraOutput("b");
    flow.terminals.add(new TerminalSpec(new PortRef(id("b"),id("error")),TerminalMode.DISCARD_AUDITED));
    var complete = flow.plan().plan();
    var tampered = new ExecutionPlan(complete.rules(),complete.graphFingerprint(),complete.planningInputFingerprint(),
        complete.planFingerprint(),complete.nodes(),complete.stages(),complete.exchanges(),List.of());
    assertThrows(IllegalArgumentException.class,() -> reverify(tampered,complete));
  }

  @Test void verifiesThatChangingAnExchangeModeCannotBypassTheApprovedRoute() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,false,"{}");
    flow.connect("switch","source","sink");
    var complete = flow.plan().plan();
    var link = complete.exchanges().get(0);
    var forged = new ExchangeSpec(link.exchangeId(),link.edge(),link.fromStage(),link.toStage(),link.outputStagePort(),
        link.inputStagePort(),Mode.FORWARD,link.targetPartition(),link.orderingProfile());
    var tampered = new ExecutionPlan(complete.rules(),complete.graphFingerprint(),complete.planningInputFingerprint(),
        complete.planFingerprint(),complete.nodes(),complete.stages(),List.of(forged),complete.terminals());
    assertThrows(IllegalArgumentException.class,() -> reverify(tampered,complete));
  }

  @Test void refusesToDropTheOnlyNodeAndItsTerminalFromAnEdgelessPlan() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    flow.terminals.add(new TerminalSpec(new PortRef(id("source"),id("out")),TerminalMode.DISCARD_AUDITED));
    var complete = flow.plan().plan();
    assertNotNull(complete);
    var empty = new ExecutionPlan(complete.rules(),complete.graphFingerprint(),complete.planningInputFingerprint(),
        complete.planFingerprint(),List.of(),List.of(),List.of(),List.of());
    assertThrows(IllegalArgumentException.class,() -> reverify(empty,complete));
  }

  @Test void usesAnAdmittedKeyRouteWhenForwardIsUnavailableButRejectsAnUnadmittedOrder() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,GROUP,GROUP_RECORD,false,false,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,false,"{}");
    flow.connect("switch","source","sink");
    assertEquals(Mode.KEY_BY,flow.plan(withProfiles(Map.of(Mode.KEY_BY,Set.of(id("ordered"))),false)).plan()
        .exchanges().get(0).mode());
    var denied = flow.plan(withProfiles(Map.of(Mode.KEY_BY,Set.of(id("unordered"))),false));
    assertNull(denied.plan());
    assertTrue(denied.issues().stream().anyMatch(issue -> issue.code().equals("EXCHANGE_MODE_UNSUPPORTED")));
  }

  @Test void checksTheStateCodecAndFormatVersion() {
    var flow = new Fixture();
    flow.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    flow.add("sink",Role.SINK,GROUP,GROUP_RECORD,false,true,"{}");
    flow.connect("switch","source","sink");
    var sink = flow.resolved.get("sink");
    var state = sink.stateDescriptors().get(0);
    flow.updateNode("sink",sink.requirements(),List.of(new StateDescriptor(state.nodeId(),state.stateName(),state.kind(),
        state.keySemantics(),state.valueSchema(),state.mapKeySchema(),state.namespaceSchema(),state.codecId(),new Revision("2"),
        state.cleanupPolicy(),state.resourceLimit())));
    assertTrue(flow.plan().issues().stream().anyMatch(issue -> issue.code().equals("NODE_EXECUTION_PROFILE_UNSUPPORTED")));
  }

  @Test void checksTimeProgressPerEdgeAndRequiresBoundedSourceEvidence() {
    var flow = line();
    var old = flow.resolved.get("sink").requirements();
    var needsEnd = new NodeRequirements.Time(old.time().domain(),old.time().profile(),false,true);
    flow.withTime("sink",needsEnd);
    var caps = withProfiles(CAPS.exchange(),true);
    assertTrue(flow.plan(caps).issues().stream().anyMatch(issue -> issue.code().equals("BOUNDED_SOURCE_PROOF_REQUIRED")));
    var source = flow.evidence.get("source");
    flow.evidence.put("source",new NodeEvidence(source.role(),source.connector(),source.fusionSafe(),
        source.independentScaling(),source.retainedPartitionOutputs(),true));
    assertNotNull(flow.plan(caps).plan());
    flow.withTime("sink",new NodeRequirements.Time(old.time().domain(),id("window"),false,true));
    assertTrue(flow.plan(caps).issues().stream().anyMatch(issue -> issue.code().equals("STAGE_TIME_OR_CHANGE_EVIDENCE_MISSING")));
  }

  @Test void pointTimePlanningRequiresMillisecondEvidenceAndDoesNotGrantDeployment() {
    var timeProfile = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
    var plannerCaps = new Capabilities(CAPS.profile(), CAPS.ordering(), Set.of(timeProfile),
        CAPS.publication(), CAPS.resourceClasses(), CAPS.async(), CAPS.state(), CAPS.changes(),
        CAPS.exchange(), CAPS.terminal(), CAPS.connectorProfiles(), CAPS.keyEncodings(), false);
    var incompatible = pointTimeLine(RECORD).plan(plannerCaps);
    assertNull(incompatible.plan());
    assertTrue(incompatible.issues().stream().anyMatch(issue ->
        issue.code().equals("STAGE_POINT_EVENT_TIME_CONTRACT_UNSUPPORTED")));

    var milliseconds = new EventContract(RECORD.contractId(), RECORD.recordKinds(), RECORD.fields(),
        RECORD.keySemantics(), new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,
            "eventTime", 1_000_000, Map.of()), RECORD.changeSemantics(), RECORD.qualityCodes());
    var compatible = pointTimeLine(milliseconds);
    assertTrue(compatible.plan().issues().stream().anyMatch(issue ->
        issue.code().equals("NODE_EXECUTION_PROFILE_UNSUPPORTED")));
    var candidate = compatible.plan(plannerCaps);
    assertTrue(candidate.issues().isEmpty(), candidate.issues().toString());
    var frozen = ExecutionPlanCodec.freeze(candidate.plan());
    assertTrue(frozen.payload().startsWith("{\"format\":\"execution-plan-storage-point-time-v1\","));
    var restored = ExecutionPlanCodec.read(frozen);
    assertEquals(frozen, ExecutionPlanCodec.freeze(restored));
    assertEquals("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(frozen, "execution-plan-storage-point-time-v1", "execution-plan-storage-v1")))
        .getMessage());
    assertTrue(restored.nodes().stream().allMatch(node ->
        node.resolved().requirements().time().profile().equals(timeProfile)));

    // 即使管理配置手动填入新 profile，旧 Worker 也仍走硬性拒绝路径。
    var connectors = Set.of(new Connector(id("connector"), MATERIAL));
    var sample = new SamplePlanAdmission.Profile(connectors, connectors, Set.of(timeProfile),
        CAPS.ordering(), CAPS.publication(), CAPS.resourceClasses());
    assertEquals("SAMPLE_TIME_RUNTIME_UNAVAILABLE",
        assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verify(restored, sample)).getMessage());
  }

  @Test void continuousPlanUsesAnExplicitStorageRevisionWithoutChangingExistingPointPlans() {
    var timeProfile = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
    var plannerCaps = new Capabilities(CAPS.profile(), CAPS.ordering(), Set.of(timeProfile),
        CAPS.publication(), CAPS.resourceClasses(), CAPS.async(), CAPS.state(), CAPS.changes(),
        CAPS.exchange(), CAPS.terminal(), CAPS.connectorProfiles(), CAPS.keyEncodings(), false);
    var milliseconds = new EventContract(RECORD.contractId(), RECORD.recordKinds(), RECORD.fields(),
        RECORD.keySemantics(), new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,
            "eventTime", 1_000_000, Map.of()), RECORD.changeSemantics(), RECORD.qualityCodes());
    var original = pointTimeLine(milliseconds);
    var point = ExecutionPlanCodec.freeze(original.plan(plannerCaps).plan());
    assertTrue(point.payload().startsWith("{\"format\":\"execution-plan-storage-point-time-v1\","));

    original.withCapability("a", "CONTINUOUS_POINT_INPUT_V1");
    var plan = original.plan(plannerCaps).plan();
    assertNotNull(plan);
    var continuous = ExecutionPlanCodec.freeze(plan);
    String continuousFormat = "execution-plan-storage-continuous-point-time-v1";
    assertTrue(continuous.payload().startsWith("{\"format\":\"" + continuousFormat + "\","));
    assertEquals(continuous, ExecutionPlanCodec.freeze(ExecutionPlanCodec.read(continuous)));
    assertEquals("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(continuous, continuousFormat, "execution-plan-storage-point-time-v1"))).getMessage());
    assertEquals("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(point, "execution-plan-storage-point-time-v1", continuousFormat))).getMessage());
  }

  @Test void freezesARealMultiStageRouteWithFixedResourcesAndCompleteGroupRevisions() {
    var flow = stageExchangeFlow(1_000_000, true);
    assertNull(flow.plan(stageExchangeCaps()).plan(), "a dependency digest alone must not authorize a relation");
    var snapshot = stageExchangeRelation();
    var result = flow.plan(stageExchangeCaps(), Map.of(id("rel-a"), snapshot));
    assertTrue(result.issues().isEmpty(), result.issues().toString());
    var plan = result.plan();
    assertEquals(6, plan.stages().size());
    assertEquals(List.of(id("gate"), id("convert"), id("relation")), plan.stages().get(1).nodeIds());
    assertEquals(List.of(Mode.FORWARD, Mode.KEY_BY, Mode.FORWARD, Mode.FORWARD, Mode.FORWARD),
        plan.exchanges().stream().map(ExchangeSpec::mode).toList());
    assertEquals(List.of("groupId"), plan.exchanges().get(2).edge().contract().changeSemantics().resultKeyFields());
    assertEquals(List.of(new TerminalSpec(new PortRef(id("gate"), id("quality-error")), TerminalMode.DISCARD_AUDITED),
        new TerminalSpec(new PortRef(id("relation"), id("relation-error")), TerminalMode.DISCARD_AUDITED)), plan.terminals());
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertTrue(frozen.payload().startsWith("{\"format\":\"execution-plan-storage-stage-exchange-time-v1\","));
    assertEquals("sha256:3240f3c87e71f36aaa190efb7ab66c9b89486848fa08ec0022b08920115edd42", frozen.digest().value());
    var restored = ExecutionPlanCodec.read(frozen);
    assertEquals(frozen, ExecutionPlanCodec.freeze(restored));
    assertEquals(Map.of(id("rel-a"), snapshot), restored.nodes().stream()
        .filter(node -> node.resolved().nodeId().equals(id("association"))).findFirst().orElseThrow().resourceSnapshots());
    assertEquals("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(frozen, "execution-plan-storage-stage-exchange-time-v1",
            "execution-plan-storage-continuous-point-time-v1"))).getMessage());
    var connector = new Connector(id("connector"), MATERIAL);
    var sample = new SamplePlanAdmission.Profile(Set.of(connector), Set.of(connector), stageExchangeCaps().time(),
        CAPS.ordering(), stageExchangeCaps().publication(), CAPS.resourceClasses());
    assertDoesNotThrow(() -> SamplePlanAdmission.verifyStageExchangeTime(restored, sample));
    assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verify(restored, sample));
    assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verifyTime(restored, sample));
  }

  @Test void refusesIncompleteGroupChangesAndSubMillisecondContractsBeforeFreezing() {
    var resources = Map.of(id("rel-a"), stageExchangeRelation());
    var incomplete = stageExchangeFlow(1_000_000, false).plan(stageExchangeCaps(), resources);
    assertNull(incomplete.plan());
    assertTrue(incomplete.issues().stream().anyMatch(issue ->
        issue.code().equals("STAGE_TIME_OR_CHANGE_EVIDENCE_MISSING")));
    var nanos = stageExchangeFlow(1, true).plan(stageExchangeCaps(), resources);
    assertNull(nanos.plan());
    assertTrue(nanos.issues().stream().anyMatch(issue ->
        issue.code().equals("STAGE_EXCHANGE_TIME_CONTRACT_UNSUPPORTED")));
  }

  @Test void scopesFixedRelationsToTheApprovedSpace() {
    var settings = new GraphPlanningProfile.Settings("stage-exchange", Set.of("ordered"),
        Set.of("stage-exchange-event-time-ms-v1"), Set.of("append", "complete-upsert"), Set.of("default"),
        Map.of(Mode.FORWARD, Set.of("ordered")),
        List.of(new GraphPlanningProfile.Binding("fixture-space", MATERIAL.value(), "{}", Role.OPERATOR,
            null, null, Set.of("out"), false, false, false)), "1",
        Set.of(NodeRequirements.AsyncMode.NONE), Set.of(), Set.of(EventContract.ChangeMode.APPEND),
        Set.of(TerminalMode.DISCARD_AUDITED), Set.of("device-key", "group-key"), false,
        List.of(new GraphPlanningProfile.FixedRelation("fixture-space", "rel-a",
            "{\"groups\":{\"G1\":[\"D1\",\"D2\"]}}")), null, null);
    var configured = new GraphPlanningProfile(settings);
    assertEquals(Map.of(id("rel-a"), stageExchangeRelation()), configured.context(id("fixture-space")).resources());
    assertTrue(configured.context(id("other-space")).resources().isEmpty());
  }

  @Test void plansAndFreezesTheMeterUnionOnlyWithAnAuthorizedCalendarAndRealBoundedSource() {
    var profile = NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1;
    var calendarConfig = "{\"zoneId\":\"Asia/Shanghai\",\"periods\":[{\"periodId\":\"morning\","
        + "\"startMillis\":0,\"endMillis\":60000}]}";
    var settings = new GraphPlanningProfile.Settings("bounded", Set.of("ordered"), Set.of(profile.value()),
        Set.of("append"), Set.of("default"), Map.of(Mode.FORWARD, Set.of("ordered")),
        List.of(new GraphPlanningProfile.Binding("fixture-space", MATERIAL.value(), "{}", Role.OPERATOR,
            null, null, Set.of("out"), false, false, false)), "1", CAPS.async(),
        Set.of(new GraphPlanningProfile.StateFormat(StateDescriptor.Kind.VALUE, SampleState.CODEC_ID.value(), "1")),
        Set.of(EventContract.ChangeMode.APPEND), Set.of(), Set.of("device-key"), true, null,
        List.of(new GraphPlanningProfile.CalendarBinding("fixture-space", "shift-1", calendarConfig)), null);
    var policy = new GraphPlanningProfile(settings);
    var calendar = policy.context(id("fixture-space")).resources();
    assertEquals(Set.of(id("shift-1")), calendar.keySet());
    assertTrue(policy.context(id("other-space")).resources().isEmpty());

    var flow = meterFlow(calendar.get(id("shift-1")));
    var source = flow.evidence.get("source");
    var connectors = Set.of(source.connector());
    var caps = policy.capabilities();
    var effective = new Capabilities(caps.profile(), caps.ordering(), caps.time(), caps.publication(), caps.resourceClasses(),
        caps.async(), caps.state(), caps.changes(), caps.exchange(), caps.terminal(), Set.of(source.connector().profile()),
        caps.keyEncodings(), caps.boundedEnd());
    var planWithoutProof = flow.plan(effective, calendar);
    assertTrue(planWithoutProof.issues().stream().anyMatch(issue -> issue.code().equals("BOUNDED_SOURCE_PROOF_REQUIRED")));
    flow.evidence.put("source", new NodeEvidence(source.role(), source.connector(), source.fusionSafe(),
        source.independentScaling(), source.retainedPartitionOutputs(), true));
    assertTrue(flow.plan(effective).issues().stream().anyMatch(issue ->
        issue.code().equals("BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED")));
    var planned = flow.plan(effective, calendar);
    assertTrue(planned.issues().isEmpty(), planned.issues().toString());
    assertEquals(new BoundedStagePlan.Range(0, 60_000), BoundedStagePlan.range(planned.plan()));
    assertEquals(4, planned.plan().stages().size());
    assertTrue(planned.plan().exchanges().stream().allMatch(edge -> edge.mode() == Mode.FORWARD));
    var coverage = planned.plan().exchanges().stream().filter(edge -> edge.edge().edgeId().value().equals("coverage"))
        .findFirst().orElseThrow();
    assertEquals(IntervalCoverageContract.contract(), coverage.edge().contract());

    var admittedPlan = planned.plan();
    var bypass = new ExecutionPlan(admittedPlan.rules(), admittedPlan.graphFingerprint(),
        admittedPlan.planningInputFingerprint(), admittedPlan.planFingerprint(), admittedPlan.nodes(),
        admittedPlan.stages(), admittedPlan.exchanges(),
        List.of(new TerminalSpec(coverage.edge().from(), TerminalMode.DISCARD_AUDITED)));
    assertEquals("BOUNDED_STAGE_TIME_TERMINAL_UNSUPPORTED",
        assertThrows(IllegalArgumentException.class, () -> BoundedStagePlan.verify(bypass)).getMessage());

    var frozen = ExecutionPlanCodec.freeze(planned.plan());
    var restored = ExecutionPlanCodec.read(frozen);
    var format = "execution-plan-storage-bounded-stage-time-v1";
    assertTrue(frozen.payload().startsWith("{\"format\":\"" + format + "\","));
    assertEquals(frozen, ExecutionPlanCodec.freeze(restored));
    assertThrows(IllegalArgumentException.class, () ->
        ExecutionPlanCodec.read(relabel(frozen, format, "execution-plan-storage-stage-exchange-time-v1")));
    assertThrows(IllegalArgumentException.class, () -> SamplePlanAdmission.verifyTime(restored,
        new SamplePlanAdmission.Profile(connectors, connectors, Set.of(profile), CAPS.ordering(), CAPS.publication(),
            CAPS.resourceClasses())));
  }

  private static Fixture meterFlow(ResourceSnapshot calendar) {
    var wire = IntervalCoverageContract.contract();
    var partition = new NodeRequirements.Partition(id("devices"), wire.keySemantics());
    var measurement = new EventContract(RECORD.contractId(), RECORD.recordKinds(), RECORD.fields(),
        wire.keySemantics(), new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,
            "eventTime", 1_000_000, Map.of()), RECORD.changeSemantics(), RECORD.qualityCodes());
    var flow = new Fixture();
    var analysis = "{\"analysisStartMillis\":0,\"analysisEndMillis\":60000,\"calendarId\":\"shift-1\",\"coverageDomain\":\"use\"}";
    flow.add("source", Role.SOURCE, partition, measurement, false, false, "{}");
    flow.add("delta", Role.OPERATOR, partition, wire, false, true, analysis);
    flow.add("total", Role.OPERATOR, partition, measurement, false, true, analysis);
    flow.add("sink", Role.SINK, partition, measurement, false, false, "{}");
    for (String key : List.of("source", "delta", "total", "sink")) {
      var old = flow.resolved.get(key);
      boolean stateful = key.equals("delta") || key.equals("total");
      flow.withTime(key, new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,
          NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1, false, stateful));
      var caps = stateful ? Set.of("INTERVAL_COVERAGE_TIME_V1", "KEYED_STATE_V1", "WATERMARK_AWARE_V1",
          "BOUNDED_FINALIZE_BEFORE_TERMINAL") : Set.of("INTERVAL_COVERAGE_TIME_V1");
      flow.resolved.put(key, new ResolvedNode(old.nodeId(), old.operatorType(), old.packageDigest(), old.canonicalConfig(),
          old.configFingerprint(), old.portShape(), old.outputContracts(), old.stateDescriptors().stream().map(state ->
              new StateDescriptor(state.nodeId(), state.stateName(), state.kind(), state.keySemantics(), state.valueSchema(),
                  state.mapKeySchema(), state.namespaceSchema(), SampleState.CODEC_ID, state.stateFormatVersion(),
                  state.cleanupPolicy(), state.resourceLimit())).toList(), flow.resolved.get(key).requirements(),
          stateful ? Map.of(calendar.resourceId(), calendar.contentDigest()) : Map.of(), caps, List.of()));
    }
    flow.connect("reading", "source", "delta");
    flow.connect("coverage", "delta", "total");
    flow.connect("result", "total", "sink");
    return flow;
  }

  @Test void rejectsAChangedFixedRelationUnderTheOriginalDigest() {
    var flow = stageExchangeFlow(1_000_000, true);
    var snapshot = stageExchangeRelation();
    var change = new ConfigurationJsonCodec().canonicalize("{\"groups\":{\"G1\":[\"D1\",\"D9\"]}}").value();
    var altered = new ResourceSnapshot(snapshot.resourceId(), snapshot.kind(), snapshot.contentDigest(),
        change, snapshot.permittedActions());
    var result = flow.plan(stageExchangeCaps(), Map.of(snapshot.resourceId(), altered));
    assertNull(result.plan());
    assertTrue(result.issues().stream().anyMatch(issue -> issue.code().equals("STAGE_EXCHANGE_FIXED_RELATION_INVALID")));
  }

  @Test void rejectsCollidingAuditedPortsWithinOneFusedStage() {
    var flow = stageExchangeFlow(1_000_000, true, "quality-error");
    var snapshot = stageExchangeRelation();
    var result = flow.plan(stageExchangeCaps(), Map.of(snapshot.resourceId(), snapshot));
    assertNull(result.plan());
    assertTrue(result.issues().stream().anyMatch(issue ->
        issue.code().equals("STAGE_EXCHANGE_TIME_TERMINAL_UNSUPPORTED")));
  }

  private static Capabilities stageExchangeCaps() {
    return new Capabilities(CAPS.profile(), CAPS.ordering(), Set.of(id("stage-exchange-event-time-ms-v1")),
        Set.of(id("append"), id("complete-upsert")), CAPS.resourceClasses(), CAPS.async(),
        Set.of(new StateFormat(StateDescriptor.Kind.VALUE, SampleState.CODEC_ID, new Revision("1"))),
        Set.of(EventContract.ChangeMode.APPEND, EventContract.ChangeMode.UPSERT), CAPS.exchange(), CAPS.terminal(),
        CAPS.connectorProfiles(), Set.of(id("device-key"), id("group-key")), false);
  }

  private static ResourceSnapshot stageExchangeRelation() {
    var description = new ConfigurationJsonCodec().canonicalize("{\"groups\":{\"G1\":[\"D1\",\"D2\"]}}");
    return new ResourceSnapshot(id("rel-a"), ResourceSnapshot.Kind.RELATION,
        io.gewu.platform.json.PlanningFingerprint.of("fixed-relation-content-v1", description.value()),
        description.value(), Set.of("read"));
  }

  private static Fixture stageExchangeFlow(long quantum, boolean complete) {
    return stageExchangeFlow(quantum, complete, "relation-error");
  }

  private static Fixture stageExchangeFlow(long quantum, boolean complete, String relationError) {
    var deviceKey = new EventContract.KeySemantics("device", List.of("entityKey"), id("device-key"));
    var groupKey = new EventContract.KeySemantics("group", List.of("entityKey"), id("group-key"));
    var devices = new NodeRequirements.Partition(id("devices"), deviceKey);
    var groups = new NodeRequirements.Partition(id("groups"), groupKey);
    var groupField = Map.of("groupId", new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
    var time = new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", quantum, Map.of());
    var append = new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true);
    var upsert = new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("groupId"), complete);
    var device = new EventContract(id("measurement"), Set.of("measurement"), Map.of(), deviceKey, time, append, Set.of("GOOD"));
    var grouped = new EventContract(id("grouped"), Set.of("measurement"), groupField, groupKey, time, append, Set.of("GOOD"));
    var revision = new EventContract(id("revision"), Set.of("measurement"),
        Map.of("groupId", groupField.get("groupId"),
            "effectiveTime", new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null)),
        groupKey, time, upsert, Set.of("GOOD"));
    var flow = new Fixture();
    flow.add("source", Role.SOURCE, devices, device, false, false, "{}");
    flow.add("gate", Role.OPERATOR, devices, device, true, false, "{}");
    flow.extraOutput("gate", "quality-error", device);
    flow.add("convert", Role.OPERATOR, devices, device, true, false, "{}");
    flow.add("relation", Role.OPERATOR, devices, grouped, true, false, "{}");
    flow.extraOutput("relation", relationError, device);
    flow.add("association", Role.OPERATOR, groups, revision, false, true, "{}");
    flow.add("condition", Role.OPERATOR, groups, revision, true, false, "{}");
    flow.add("alarm", Role.OPERATOR, groups, grouped, false, true, "{}");
    flow.add("sink", Role.SINK, groups, grouped, false, false, "{}");
    var order = List.of("source", "gate", "convert", "relation", "association", "condition", "alarm", "sink");
    order.forEach(node -> {
      var old = flow.resolved.get(node);
      var requirements = old.requirements();
      boolean changing = Set.of("association", "condition").contains(node);
      var demands = new NodeRequirements(requirements.partition(), new NodeRequirements.Time(
          EventContract.TimeDomain.EVENT_TIME, id("stage-exchange-event-time-ms-v1"),
          Set.of("condition", "alarm").contains(node), false), requirements.orderingProfile(),
          requirements.asyncMode(), Set.of(changing ? EventContract.ChangeMode.UPSERT : EventContract.ChangeMode.APPEND),
          id(changing ? "complete-upsert" : "append"), requirements.resourceClass());
      var state = old.stateDescriptors().stream().map(value -> new StateDescriptor(value.nodeId(), value.stateName(),
          value.kind(), value.keySemantics(), value.valueSchema(), value.mapKeySchema(), value.namespaceSchema(),
          SampleState.CODEC_ID, value.stateFormatVersion(), value.cleanupPolicy(), value.resourceLimit())).toList();
      var dependencies = Set.of("relation", "association").contains(node)
          ? Map.of(id("rel-a"), stageExchangeRelation().contentDigest()) : Map.<Identity, PackageDigest>of();
      flow.resolved.put(node, new ResolvedNode(old.nodeId(), old.operatorType(), old.packageDigest(), old.canonicalConfig(),
          old.configFingerprint(), old.portShape(), old.outputContracts(), state, demands, dependencies,
          state.isEmpty() ? Set.of("STAGE_EXCHANGE_TIME_V1") : Set.of("STAGE_EXCHANGE_TIME_V1", "KEYED_STATE_V1"), List.of()));
    });
    for (int i = 1; i < order.size(); i++) flow.connect("edge-" + i, order.get(i - 1), order.get(i));
    flow.terminals.add(new TerminalSpec(new PortRef(id("gate"), id("quality-error")), TerminalMode.DISCARD_AUDITED));
    flow.terminals.add(new TerminalSpec(new PortRef(id("relation"), id(relationError)), TerminalMode.DISCARD_AUDITED));
    return flow;
  }

  private static Fixture pointTimeLine(EventContract output) {
    var fixture = new Fixture();
    fixture.add("source", Role.SOURCE, UNKEYED, output, false, false, "{}");
    fixture.add("a", Role.OPERATOR, UNKEYED, output, true, false, "{}");
    fixture.add("sink", Role.SINK, UNKEYED, output, false, false, "{}");
    for (String node : List.of("source", "a", "sink")) {
      fixture.withTime(node, new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,
          NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false));
    }
    fixture.connect("first", "source", "a");
    fixture.connect("last", "a", "sink");
    return fixture;
  }

  private static ExecutionPlanCodec.Frozen relabel(ExecutionPlanCodec.Frozen frozen, String from, String to) {
    var payload = frozen.payload().replace("\"format\":\"" + from + "\"", "\"format\":\"" + to + "\"");
    return new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)), payload);
  }

  private static Capabilities withProfiles(Map<Mode,Set<Identity>> routes,boolean bounded) {
    return new Capabilities(CAPS.profile(),CAPS.ordering(),Set.of(id("event-time"),id("window")),CAPS.publication(),
        CAPS.resourceClasses(),CAPS.async(),CAPS.state(),CAPS.changes(),routes,CAPS.terminal(),CAPS.connectorProfiles(),
        CAPS.keyEncodings(),bounded);
  }

  private static void reverify(ExecutionPlan actual,ExecutionPlan expected) {
    var edges = new ArrayList<EdgeSpec>();
    var modes = new HashMap<Identity,Mode>();
    var inlined = new HashSet<Identity>();
    for (var stage : expected.stages()) {
      for (var edge : stage.internalEdges()) {
        edges.add(edge);
        modes.put(edge.edgeId(),Mode.FORWARD);
        inlined.add(edge.edgeId());
      }
    }
    for (var exchange : expected.exchanges()) {
      edges.add(exchange.edge());
      modes.put(exchange.edge().edgeId(),exchange.mode());
    }
    ExecutionPlanVerifier.verify(actual,expected.nodes(),edges,expected.terminals(),modes,inlined);
  }

  private static Fixture line() {
    var graph = new Fixture();
    graph.add("source",Role.SOURCE,UNKEYED,RECORD,false,false,"{}");
    graph.add("a",Role.OPERATOR,UNKEYED,RECORD,true,false,"{}");
    graph.add("b",Role.OPERATOR,UNKEYED,RECORD,true,false,"{}");
    graph.add("sink",Role.SINK,UNKEYED,RECORD,false,false,"{}");
    graph.connect("first","source","a");
    graph.connect("middle","a","b");
    graph.connect("last","b","sink");
    return graph;
  }

  /** 测试用的包解析证据由本夹具提供；冻结计划由实际阶段 Planner 和编解码器生成。 */
  static ExecutionPlan planNodeSample(LogicalGraph graph) {
    var sample = new Fixture();
    var roles = List.of(Role.SOURCE,Role.OPERATOR,Role.SINK);
    for (int index = 0; index < graph.nodes().size(); index++) {
      var n = graph.nodes().get(index);
      sample.add(n.nodeId(),roles.get(index),UNKEYED,RECORD,false,false,n.configJson());
    }
    for (var edge : graph.edges()) {
      assertEquals("out",edge.from().portId());
      assertEquals("in",edge.to().portId());
      sample.connect(edge.edgeId(),edge.from().nodeId(),edge.to().nodeId());
    }
    var result = sample.plan();
    assertTrue(result.issues().isEmpty(),result.issues().toString());
    return result.plan();
  }

  private static final class Fixture {
    final List<LogicalGraph.Node> nodes = new ArrayList<>();
    final List<LogicalGraph.Edge> edges = new ArrayList<>();
    final Map<String, GraphSemanticAnalyzer.Discovery> discovered = new LinkedHashMap<>();
    final Map<String, ResolvedNode> resolved = new LinkedHashMap<>();
    final Map<String, EventContract> edgeContracts = new LinkedHashMap<>();
    final Map<String, NodeEvidence> evidence = new LinkedHashMap<>();
    final List<TerminalSpec> terminals = new ArrayList<>();

    void add(String node,Role role, NodeRequirements.Partition partition,EventContract output,boolean fusion,
        boolean stateful,String raw) {
      var config = new ConfigurationJsonCodec().canonicalize(raw);
      var ports = new ArrayList<PortContract>();
      if (role != Role.SOURCE) ports.add(port("in",PortContract.Direction.INPUT,1));
      if (role != Role.SINK) ports.add(port("out",PortContract.Direction.OUTPUT,1));
      var shape = new PortShape(ports);
      var state = stateful ? List.of(new StateDescriptor(id(node),"max",StateDescriptor.Kind.VALUE,
          partition.keySemantics(),ValueType.Primitive.INT64,null,null,id("state"),new Revision("1"),
          StateDescriptor.CleanupPolicy.retained(),new StateDescriptor.ResourceLimit(1024,1))) : List.<StateDescriptor>of();
      var requirements = new NodeRequirements(partition,new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,
          id("event-time"),false,false),id("ordered"),NodeRequirements.AsyncMode.NONE,
          output.changeSemantics().modes(),id("append"),id("default"));
      nodes.add(new LogicalGraph.Node(node,PACKAGE,raw));
      discovered.put(node,new GraphSemanticAnalyzer.Discovery(node,PACKAGE,id("attempt"),config.json(),config.fingerprint(),shape,MATERIAL));
      resolved.put(node,new ResolvedNode(id(node),PACKAGE.operatorType(),MATERIAL,new ConfigView(config.value()),config.fingerprint(),
          shape,role == Role.SINK ? Map.of() : Map.of("out",output),state,requirements,Map.of(),Set.of(),List.of()));
      evidence.put(node,new NodeEvidence(role,role == Role.OPERATOR ? null : new Connector(id("connector"),MATERIAL),
          fusion,false,role == Role.SINK ? Set.of() : Set.of("out"),false));
    }

    void replace(String node,Role role,NodeRequirements.Partition partition,EventContract output,boolean fusion,
        boolean stateful,String config) {
      nodes.removeIf(candidate -> candidate.nodeId().equals(node));
      add(node,role,partition,output,fusion,stateful,config);
    }

    void extraOutput(String node) {
      extraOutput(node, "error", RECORD);
    }

    void extraOutput(String node, String portId, EventContract contract) {
      var value = resolved.get(node);
      var ports = new ArrayList<>(value.portShape().ports());
      ports.add(port(portId,PortContract.Direction.OUTPUT,0));
      var outputs = new HashMap<>(value.outputContracts());
      outputs.put(portId,contract);
      var shape = new PortShape(ports);
      var proof = discovered.get(node);
      discovered.put(node,new GraphSemanticAnalyzer.Discovery(node,PACKAGE,id("attempt"),proof.canonicalConfigJson(),
          proof.configFingerprint(),shape,proof.resourceContextFingerprint()));
      resolved.put(node,new ResolvedNode(value.nodeId(),value.operatorType(),value.packageDigest(),value.canonicalConfig(),
          value.configFingerprint(),shape,outputs,value.stateDescriptors(),value.requirements(),Map.of(),Set.of(),List.of()));
    }

    void connect(String edge,String from,String to) {
      edges.add(new LogicalGraph.Edge(edge,new LogicalGraph.Endpoint(from,"out"),new LogicalGraph.Endpoint(to,"in")));
      edgeContracts.put(edge,resolved.get(from).outputContracts().get("out"));
    }

    void updateNode(String key,NodeRequirements requirements,List<StateDescriptor> state) {
      var old = resolved.get(key);
      resolved.put(key,new ResolvedNode(old.nodeId(),old.operatorType(),old.packageDigest(),old.canonicalConfig(),
          old.configFingerprint(),old.portShape(),old.outputContracts(),state,requirements,old.fixedDependencies(),
          old.requiredCapabilities(),old.diagnostics()));
    }

    Result plan() {
      return plan(CAPS);
    }

    Result plan(Capabilities caps) {
      return new StagePlanner().plan(new GraphSemanticAnalyzer.Result(new LogicalGraph(nodes,edges),
          discovered,resolved,edgeContracts,List.of()),evidence,terminals,caps);
    }

    Result plan(Capabilities caps, Map<Identity, ResourceSnapshot> resources) {
      return new StagePlanner().plan(new GraphSemanticAnalyzer.Result(new LogicalGraph(nodes,edges),
          discovered,resolved,edgeContracts,List.of()), evidence, terminals, caps, resources);
    }

    void withTime(String key,NodeRequirements.Time time) {
      var node = resolved.get(key);
      var old = node.requirements();
      updateNode(key,new NodeRequirements(old.partition(),time,old.orderingProfile(),old.asyncMode(),old.outputChanges(),
          old.publicationProfile(),old.resourceClass()),node.stateDescriptors());
    }

    void withCapability(String key, String capability) {
      var old = resolved.get(key);
      resolved.put(key, new ResolvedNode(old.nodeId(), old.operatorType(), old.packageDigest(), old.canonicalConfig(),
          old.configFingerprint(), old.portShape(), old.outputContracts(), old.stateDescriptors(), old.requirements(),
          old.fixedDependencies(), Set.of(capability), old.diagnostics()));
    }
  }

  private static PortContract port(String key,PortContract.Direction direction,int min) {
    var requirement = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(),Set.of("GOOD"),false);
    return new PortContract(key,direction,"data",new PortContract.Cardinality(min,2),requirement,
        direction == PortContract.Direction.INPUT ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED,null);
  }

  private static EventContract event(String kind,String key,Map<String,EventContract.Field> fields) {
    return new EventContract(id("temperature"),Set.of("measurement"),fields,
        new EventContract.KeySemantics(kind,List.of(key),id("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),Set.of("GOOD"));
  }

  private static Identity id(String value) { return new Identity(value); }
}
