package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 从空白图走工作台 API。仅借用已有的测点、脚本和报告存储，图、回执、分区均取自本次请求。 */
class WindowFormTrialIT {
  @TempDir Path root;
  private MockMvc mvc;

  private static final class Host implements GraphPointBindings.Reader, ScenarioWindowSource {
    ScenarioPlanningTest.WindowInput data;
    Approval source;
    boolean revoked;

    void bind(WindowTrialPackages packages, String revision) throws Exception {
      data = ScenarioPlanningTest.windowInput(packages.digests(), revision);
      var binding = packages.source();
      var descriptor = PlanningFingerprint.of("window-test-connector",
          List.of(binding.digest(), data.digest(), data.snapshot().ref()));
      source = new Approval(binding, "{}", new ExecutionPlan.Connector(new Identity("isolated-samples"), descriptor),
          data.snapshot().ref());
    }

    public Optional<Approval> resolve(String bearer, Identity space, Identity group, Revision revision,
                                      PackageDigest digest) {
      if (revoked || !AUTH.equals(bearer) || !source.snapshot().spaceId().equals(space)
          || !source.snapshot().groupId().equals(group) || !source.snapshot().revision().equals(revision)
          || !data.digest().equals(digest.value())) throw new GraphException("ACCESS_DENIED", 403);
      return Optional.of(source);
    }

    public JsonNode directory(String bearer, Identity space) {
      return AUTH.equals(bearer) && source.snapshot().spaceId().equals(space) ? data.directory() : null;
    }

    public BindingSnapshot read(String bearer, AssetBindingSnapshot.SnapshotRef ref, Duration remaining) {
      return AUTH.equals(bearer) && source.snapshot().equals(ref) ? data.snapshot() : null;
    }

    String grants() {
      return write(List.of(Map.of("spaceId", ACTOR.spaceId(), "bindingDigest", data.digest(),
          "progress", "NONE", "reliableCutoff", true, "capabilities", TrialPlan.CAPS)));
    }
  }

  private String send(MockHttpServletRequestBuilder request, int expected) throws Exception {
    var response = mvc.perform(request.header("Authorization", AUTH)).andReturn().getResponse();
    var body = response.getContentAsString(UTF_8);
    assertEquals(expected, response.getStatus(), body);
    return body;
  }

  private JsonNode submit(String path, Object data, int status) throws Exception {
    return read(send(post(path).contentType("application/json").content(write(data)), status));
  }

  @Test void savesAndReplaysTheSameNewWindowRevision() throws Exception { exercise(false); }

  @Test void approvedArchiveAndScopedGrant() throws Exception { exercise(true); }

  private void exercise(boolean installed) throws Exception {
    try (var packages = new WindowTrialPackages(root, installed)) {
      var rows = new WindowTrialRows();
      var host = new Host();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var directory = new WindowSourceDirectory(authority, () -> {
        var ref = host.source.snapshot();
        return write(List.of(new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(),
            host.revoked ? "other" : ACTOR.actorId(), ref.groupId().value(),
            host.data.directory().at("/groups/0/revision").asString(),
            host.data.digest(), ref.revision().value(), ref.contentDigest().value(), packages.source().digest(),
            packages.source().generation(), host.source.connector().descriptorDigest().value(), Long.MAX_VALUE)));
      });
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var approvals = new java.util.concurrent.atomic.AtomicReference<>("[]");
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(host), null, host::grants, Optional.of(installed ? directory : host), null,
          new WindowPublication(approvals::get, preparation));
      var catalog = new TrialCatalog(root, preparation, rows.drafts, Optional.of(service));
      var reports = new TrialReplayIT();
      var permissions = mock(HttpPackageGraphClient.class);
      when(permissions.authorizeDebug(AUTH, ACTOR.spaceId(), true)).thenReturn(ACTOR);
      var trials = new IsolatedTrials(permissions, catalog, reports.store, Clock.systemUTC());
      mvc = MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(service, null, null, Optional.empty()),
          new IsolatedTrialController(trials)).build();

      var created = submit(BASE + "/graphs", Map.of("requestId", "new-window", "title", "空白"), 201);
      var graph = string(created, "graphId");
      var path = BASE + "/graphs/" + graph;
      host.bind(packages, string(created, "resultRevision"));
      var form = submit(path + "/scenario-forms", host.data.request(), 200);
      assertTrue(form.path("diagnostics").isEmpty(), form::toString);
      var edit = form.get("edit");
      var preview = submit(path + "/plan-preview", edit, 200);
      assertEquals("PRECHECKED", preview.at("/scenario/status").asString(), preview::toString);
      assertEquals("PARTIAL", preview.at("/analysis/status").asString());
      assertTrue(preview.at("/analysis/plan").isNull());
      var saved = submit(path + "/saves", edit, 200);
      assertEquals("COMMITTED", string(saved, "phase"));
      assertEquals(saved, read(send(get(BASE + "/graph-save-requests/save"), 200)));

      var revision = new Revision(string(saved, "resultRevision"));
      reports.revision = revision.value();
      var ref = new GraphRef(ACTOR.spaceId(), graph, revision.value());
      var route = path + "/revisions/" + revision.value();
      var original = read(send(get(route), 200));
      for (var field : List.of("title", "graphJson", "editorStateJson")) assertEquals(edit.get(field), original.get(field));
      var intent = rows.saves.committedForRevision(ACTOR, graph, revision);
      assertEquals(intent.prepared(), rows.drafts.snapshot(ACTOR, graph, revision));
      assertEquals("PARTIAL", intent.analysisState());
      assertEquals(preview.at("/scenario/fingerprint"), read(intent.analysisJson()).get("scenarioTrialFingerprint"));
      assertEquals(3, packages.held.size());
      var held = Map.copyOf(packages.held);
      var assets = write(host.data.directory());
      var script = script(true, false, true, true);
      if (installed) host.source = directory.resolve(AUTH, new Identity(ACTOR.spaceId()),
          host.source.snapshot().groupId(), new Revision(read(edit.path("editorStateJson").asString())
              .at("/scenarioPlan/groupRevision").asString()), new PackageDigest(host.data.digest())).orElseThrow();
      var materials = bundle(intent.prepared(), revision, host, Map.copyOf(packages.proofs), script);
      var file = root.resolve(TrialCatalog.file(ACTOR, ref));
      Files.writeString(file, write(materials));

      var endpoint = route + "/isolated-trial-plan";
      var plan = ((Plan) CODEC.read(send(get(endpoint), 200)).data()).plan();
      var graphDigest = PackageDigest.ofBytes(intent.prepared().graphJson().getBytes(UTF_8)).value();
      if (installed) {
        assertEquals("WINDOW_PUBLICATION_DENIED", assertThrows(GraphException.class, () ->
            service.publication(AUTH, ACTOR, graph, revision, false)).code());
        approvals.set(write(List.of(new WindowPublication.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(),
            ACTOR.actorId(), graph, revision.value(), host.data.digest(), host.source.snapshot().contentDigest().value(),
            graphDigest, Long.MAX_VALUE))));
        var published = service.publication(AUTH, ACTOR, graph, revision, false);
        var frozen = ExecutionPlanCodec.freeze(published.graph().plan());
        var restored = ExecutionPlanCodec.read(frozen);
        assertTrue(EventPlan.uses(restored));
        assertFalse(SamplingPlan.uses(restored));
        var admission = new EventAdmission(published.admission().receipts());
        var format = new OperatorPlanAdmission.Format(io.gewu.platform.sdk.StateDescriptor.Kind.VALUE,
            new Identity("public-value-json"), new Revision("1"));
        var target = new OperatorPlanAdmission.Target(TrialPlan.CAPS, Set.of(format), Set.of(new Identity("default")),
            Map.of(), Set.of(new Identity("window"), new Identity("equal")), true);
        var limits = new SamplingAdmission.Capacity(1, 1, 1, 65536, 128, 16384, 64);
        var compiled = admission.compile(restored, host.data.snapshot(), target, limits);
        assertEquals(List.of(2, 2, 1), compiled.partitions().request().stages().stream()
            .map(s -> s.members().size()).toList());
        var denied = new OperatorPlanAdmission.Target(TrialPlan.CAPS, Set.of(format), target.resourceClasses(),
            Map.of(), Set.of(), true);
        assertThrows(IllegalArgumentException.class, () -> admission.compile(restored, host.data.snapshot(), denied, limits));
        approvals.set("[]");
        assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, true));
      }
      var inputs = new WindowTrialBundle.Inputs(graphDigest, "1", 65536, 128, 16384, 64, List.of(script));
      if (installed) Files.writeString(Path.of("target/window-replay-script.json"), write(script));
      Files.writeString(file, write(inputs).replace(graphDigest, packages.source().digest()));
      assertEquals("TRIAL_LAYOUT_MISMATCH", read(send(get(endpoint), 409)).path("code").asString());
      Files.writeString(file, write(inputs));
      assertEquals(plan, ((Plan) CODEC.read(send(get(endpoint), 200)).data()).plan());
      assertEquals(ref, plan.graph());
      assertEquals(packages.digests().get(TrialPlan.GROUP), plan.packageDigest());
      var trial = new Trial(new RequestRef(Action.TRIAL, ref, "same-window-trial"), plan,
          script.sampleVersion(), script.clockScriptId(), script.expectationId(), "ISOLATED");
      var command = CODEC.write(new WorkbenchJsonCodec.Message("trial", trial));
      var result = send(post(path + "/isolated-trials").contentType("application/json").content(command), 200);
      var report = (Report) CODEC.read(result).data();
      assertEquals(trial, report.trial());
      assertTrue(report.passed(), result);
      var lookup = BASE + "/trial-requests/" + trial.request().requestId();
      assertEquals(result, send(get(lookup), 200));
      var detail = decode(send(get(lookup + "/output"), 200), IsolatedTrials.Detail.class);
      assertFalse(detail.stale());
      assertEquals("COMPLETED", detail.output().status());
      assertEquals(List.of(new TrialReplay.Value(10000, "26")), detail.output().actual());
      var records = detail.output().records().stream().map(new EventRecordJsonCodec()::decode).toList();
      assertEquals(List.of("P101", "P102", "U01"), records.stream()
          .map(event -> ((PublicValue.TextValue) event.entityKey()).value()).toList());
      assertEquals(List.of("windowMember", "windowMember", "windowGroup"),
          records.stream().map(EventRecord::recordKind).toList());
      assertEquals(List.of("12", "40", "26"), records.stream()
          .map(event -> (PublicValue.DecimalValue) event.payload().values().get("mean"))
          .map(value -> value.value().stripTrailingZeros().toPlainString()).toList());
      assertTrue(detail.output().namespace().startsWith("trial-"));
      assertEquals(1L, detail.output().trace().stream().filter(step -> "LATE".equals(step.decision())).count());
      assertTrue(detail.output().trace().stream().anyMatch(step -> step.kind() == TrialReplay.Kind.RESTART));

      // 目录错版、撤权和旧修订都必须重新拒绝。原号查证不能触发第二次回放或改写原图。
      assertEquals("GRAPH_REVISION_CONFLICT", read(send(get(path + "/revisions/0/isolated-trial-plan"), 409))
          .path("code").asString());
      host.revoked = true;
      send(get(endpoint), 403);
      host.revoked = false;
      Files.writeString(file, write(materials).replace(host.source.connector().descriptorDigest().value(),
          packages.source().digest()));
      assertEquals("TRIAL_LAYOUT_MISMATCH", read(send(get(endpoint), 409)).path("code").asString());
      assertEquals(result, send(post(path + "/isolated-trials").contentType("application/json").content(command), 200));
      assertEquals(1, reports.reports.size());
      assertEquals(original, read(send(get(path), 200)));
      assertEquals(intent, rows.saves.committedForRevision(ACTOR, graph, revision));
      assertEquals(held, packages.held);
      assertEquals(assets, write(host.data.directory()));
      assertEquals("GRAPH_PLAN_NOT_VALID", assertThrows(GraphException.class, () -> preparation.forRun(ACTOR,
          graph, revision, new PackageDigest(plan.planFingerprint()))).code());

      var evidence = Map.of("form", form, "saved", saved, "original", original, "held", held,
          "plan", plan, "partitionDigest", materials.partitionDigest(), "bindingDigest", materials.bindingDigest(),
          "report", report, "output", detail.output(), "actorId", ACTOR.actorId());
      Files.writeString(Path.of(installed ? "target/approved-window.json" : "target/window-form-trial.json"), write(evidence));
    }
  }

  /** 从已提交原件的实际顺序和逐节点 HTTP 回执构建目录。不得借用旧图的节点名、边名或指纹。 */
  private static TrialCatalog.Bundle bundle(PreparedGraphSnapshot snapshot, Revision revision, Host host,
      Map<String, TrialCatalog.ProofPair> pairs, TrialReplay.Script script) {
    var input = input("trial", revision.value(), snapshot.title(), snapshot.graphJson(), snapshot.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(input.graph());
    assertTrue(topology.issues().isEmpty());
    assertEquals(List.of("source", "window", "equal"), topology.order());
    assertEquals(Set.copyOf(topology.order()), pairs.keySet());
    var frozen = host.data.snapshot();
    var stages = new ArrayList<Stage>();
    var exchanges = new ArrayList<Exchange>();
    var receipts = new ArrayList<PackageDigest>();
    var caps = TrialPlan.CAPS.stream().sorted().map(Identity::new).toList();
    for (var name : topology.order()) {
      var pair = pairs.get(name);
      var proof = OperatorPlanAdmission.Proof.capture(pair.discovery(), pair.discovered(),
          pair.resolution(), pair.resolved());
      receipts.add(proof.response().discoveryDigest());
      var node = proof.response().resolved();
      var demands = node.requirements();
      assertEquals(name, node.nodeId().value());
      var keys = name.equals("equal") ? List.of(frozen.ref().groupId()) : frozen.members();
      stages.add(new Stage(node.nodeId(), demands.partition(), demands.orderingProfile(), caps,
          List.of(new Budget(65536, 128, caps)), null,
          keys.stream().map(key -> new Member(key, 16384, 64, null)).toList()));
      for (var edge : topology.edges()) {
        if (!edge.to().nodeId().equals(name)) continue;
        var id = new Identity(edge.edgeId());
        var from = new Identity(edge.from().nodeId());
        exchanges.add(name.equals("equal") ? Exchange.toGroup(id, from, node.nodeId(), frozen)
            : new Exchange(id, from, node.nodeId(), null, List.of()));
      }
    }
    var digest = PackageDigest.ofBytes(input.graphJson().getBytes(UTF_8));
    var source = host.source.connector();
    var basis = PlanningFingerprint.of("trial-resolutions", receipts);
    var fingerprint = PlanningFingerprint.of("trial-plan", List.of(digest, basis, source.profile(), source.descriptorDigest()));
    var layout = LogicalPartitionPlan.freeze(new Request(fingerprint, Preference.BALANCED, 1, 1, stages, exchanges),
        Strategy.STABLE);
    return new TrialCatalog.Bundle(source, layout.digest().value(), layout.payload(), pairs,
        frozen.ref().contentDigest().value(), frozen.ref().groupId().value(), frozen.ref().revision().value(),
        frozen.ref().contentDigest().value(), new AssetBindingSnapshotJsonCodec().write(frozen), "1", List.of(script));
  }
}
