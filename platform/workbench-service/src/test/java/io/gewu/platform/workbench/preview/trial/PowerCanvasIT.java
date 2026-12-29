package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.api.IsolatedTrialController;
import io.gewu.platform.workbench.graph.api.GraphWorkbenchController;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.ACTOR;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.AUTH;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.*;

/** 浏览器经工作台建图、纠错和保存，来源和积分包复用发布测试的发行件。目录与持久层使用隔离夹具。 */
class PowerCanvasIT {
  @TempDir Path root;

  @Test void minuteRevisionAndReceiptRecovery() throws Exception {
    try (var packages = new WindowTrialPackages(root, false, Path.of("../operator-examples/power-integral/target/packages"))) {
      var rows = new WindowTrialRows();
      var host = new PowerPublicationIT.Host();
      host.data = ScenarioPlanningTest.powerInput(packages.digests(), "0");
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var source = new AtomicReference<>(write(List.of(PowerPublicationIT.powerGrant(packages, host.data))));
      var directory = new WindowSourceDirectory(authority, () -> "[]", () -> "[]", () -> "[]", source::get);
      var time = new AtomicReference<>(host.grants());
      var original = write(List.of(PowerPublicationIT.output()));
      var changed = write(List.of(((ObjectNode) PowerPublicationIT.output()).put("bindingRevision", "8")));
      var outputs = new AtomicReference<>(original);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(host, () -> "", outputs::get), null, time::get, Optional.of(directory), null, null);
      var controller = new GraphWorkbenchController(service, null, null, Optional.empty());
      var reports = new TrialReplayIT();
      when(reports.permissions.authorizeDebug(AUTH, "plant", true)).thenReturn(ACTOR);
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var catalog = new TrialCatalog(root, preparation, rows.drafts, Optional.of(service));
      var trials = new IsolatedTrials(reports.permissions, catalog, reports.store, Clock.systemUTC());
      var mvc = MockMvcBuilders.standaloneSetup(controller, new IsolatedTrialController(trials)).build();

      var graph = new AtomicReference<String>();
      var choices = new AtomicInteger();
      var saves = new AtomicInteger();
      var enrolled = new HashSet<GraphRef>();
      var protectedBefore = new AtomicReference<Map<String, GraphReferenceProof>>();
      var draftBefore = new AtomicReference<PreparedGraphSnapshot>();
      var digest = host.data.snapshot().ref().contentDigest().value();
      WorkbenchBrowser.run(mvc, "plant", "power-canvas-local",
          write(Map.of("catalog", packages.catalog(), "scriptJson", write(PowerTrialSamples.sample()))), call -> {
            var path = string(call, "path");
            if (path.endsWith("/isolated-trials")) {
              protectedBefore.set(Map.copyOf(packages.held));
              draftBefore.set(rows.drafts.get(ACTOR, graph.get()).snapshot());
            }
            if (path.endsWith("/output")) {
              assertEquals(protectedBefore.get(), packages.held);
              assertEquals(draftBefore.get(), rows.drafts.get(ACTOR, graph.get()).snapshot());
            }
            if (path.endsWith("/isolated-trial-plan")) {
              var draft = rows.drafts.get(ACTOR, graph.get());
              reports.revision = draft.revision();
              var ref = new GraphRef("plant", graph.get(), draft.revision());
              if (enrolled.add(ref)) PowerTrialSamples.install(root, ref, draft.snapshot(), digest);
            }
            // 先在选择后撤权、改版，再在已通过预检的第二次保存前改版。拒绝和回执均由控制器产生。
            if (path.endsWith("/output-targets") && saves.get() < 2) outputs.set(original);
            if (path.endsWith("/scenario-forms") && call.path("body").has("powerTarget")) {
              switch (choices.incrementAndGet()) {
                case 1 -> outputs.set("[]");
                case 2 -> outputs.set(changed);
              }
            }
            if (path.endsWith("/saves")) {
              graph.set(path.split("/")[6]);
              if (saves.incrementAndGet() == 2) outputs.set(changed);
            }
          });
      assertEquals(4, choices.get());
      assertEquals(3, saves.get());
      var audit = rows.drafts.snapshot(ACTOR, graph.get(), new Revision("1"));
      var http = rows.drafts.snapshot(ACTOR, graph.get(), new Revision("2"));
      assertEquals(http, rows.drafts.get(ACTOR, graph.get()).snapshot());
      assertEquals("DISCARD_AUDITED", read(audit.graphJson()).at("/terminals/0/mode").asString());
      assertEquals(0, read(audit.editorStateJson()).at("/scenarioPlan/targets").size());
      var terminal = read(http.graphJson()).at("/terminals/0");
      assertEquals("HTTP_RECEIPT", string(terminal, "mode"));
      assertEquals("energy", string(terminal, "targetId"));
      assertEquals("8", string(terminal, "bindingRevision"));
      assertEquals("8", read(http.editorStateJson()).at("/scenarioPlan/targets/0/bindingRevision").asString());
      assertEquals(read(audit.graphJson()).get("nodes"), read(http.graphJson()).get("nodes"));
      assertEquals(2, reports.reports.size());
      assertEquals(Set.of("1", "2"), enrolled.stream().map(GraphRef::graphRevision).collect(java.util.stream.Collectors.toSet()));
      var namespaces = new HashSet<String>();
      var held = Map.copyOf(packages.held);
      for (var entry : reports.reports.entrySet()) {
        var evidence = entry.getValue();
        var plan = evidence.report().trial().plan();
        var revision = plan.graph().graphRevision();
        assertTrue(namespaces.add(evidence.output().namespace()));
        assertEquals("1".equals(revision), trials.lookup(AUTH, "plant", entry.getKey()).stale());
        assertEquals(PowerTrialSamples.sample().expected(), evidence.output().actual());
        assertEquals(2, evidence.output().records().size());
        var proof = read(("1".equals(revision) ? audit : http).analysisJson());
        assertNotEquals(string(proof, "powerPublicationFingerprint"), string(proof, "powerTrialFingerprint"));
        assertNotEquals(string(proof, "powerPublicationFingerprint"), plan.planFingerprint());
      }

      var ref = new GraphRef("plant", graph.get(), "2");
      var candidate = catalog.current(AUTH, ACTOR, ref);
      assertNotNull(io.gewu.platform.plan.PowerPlan.receipt(candidate.plan().compiled().graph()));
      assertEquals("8", candidate.impact().target());
      var earlier = reports.reports.values().stream()
          .filter(e -> e.report().trial().plan().graph().graphRevision().equals("1")).findFirst().orElseThrow();
      assertEquals(Decision.RETRIAL, IsolatedTrials.compare(candidate.plan().ref(), earlier, candidate.impact(),
          new TargetReview("8", true, true, true, true)).decision());
      boundaries(catalog, candidate.plan());
      var material = Files.readString(root.resolve(TrialCatalog.file(ACTOR, ref)));
      var checked = service.recheckScenarioTrial(AUTH, ACTOR, graph.get(), new Revision("2"), http);
      var scriptChanged = ScenarioTrialBundle.prepare(ACTOR, ref, http, checked, preparation,
          material.replace("two-pumps", "other-sample"));
      assertNotEquals(candidate.plan().ref(), scriptChanged.plan().ref());
      var invalid = Map.of("TRIAL_LAYOUT_MISMATCH", material.replace(digest, candidate.plan().ref().packageDigest()),
          "TRIAL_TARGET_MISMATCH", material.replace("\"targetRevision\":\"8\"", "\"targetRevision\":\"7\""),
          "TRIAL_CLOCK_MISMATCH", material.replace("\"validMillis\":15000", "\"validMillis\":15001"));
      for (var denied : invalid.entrySet()) {
        assertEquals(denied.getKey(), assertThrows(GraphException.class, () ->
            ScenarioTrialBundle.prepare(ACTOR, ref, http, checked, preparation, denied.getValue())).code());
      }
      packages.held.clear();
      assertEquals("GRAPH_PLAN_PACKAGE_UNPROTECTED", assertThrows(GraphException.class, () ->
          ScenarioTrialBundle.prepare(ACTOR, ref, http, checked, preparation, material)).code());
      packages.held.putAll(held);
      assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, "plant", new GraphRef("plant", graph.get(), "1"))).code());
      outputs.set(original);
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, "plant", ref)).code());
      // 已拿到计划仍须在提交时重新核验目录。撤权不能改成审计终点继续运行。
      outputs.set("[]");
      var denied = new Trial(new RequestRef(Action.TRIAL, ref, "revoked"), candidate.plan().ref(),
          "two-pumps", "minute", "expiry", "ISOLATED");
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.run(AUTH, "plant", graph.get(), denied)).code());
      outputs.set(changed);
      time.set("[]");
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, "plant", ref)).code());
      time.set(host.grants());
      source.set("[]");
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, "plant", ref)).code());
      when(reports.permissions.authorizeDebug(AUTH, "plant", true)).thenThrow(new GraphException("FORBIDDEN", 403));
      assertEquals(403, assertThrows(GraphException.class, () -> trials.plan(AUTH, "plant", ref)).status());
      assertEquals(held, packages.held);
      assertEquals(2, reports.reports.size());
      assertEquals(http, rows.drafts.get(ACTOR, graph.get()).snapshot());
      assertEquals(audit, rows.drafts.snapshot(ACTOR, graph.get(), new Revision("1")));
    }
  }

  private static void boundaries(TrialCatalog catalog, TrialPlan plan) throws Exception {
    var script = PowerTrialSamples.sample();
    var steps = new ArrayList<>(script.steps());
    steps.remove(steps.size() - 1);
    var partial = catalog.execute(plan, new Script("s", "c", "e", steps, 60000, script.expected()));
    assertEquals("WAITING", partial.status());
    assertEquals(script.expected().subList(0, 1), partial.actual());
    var late = new ArrayList<>(script.steps());
    late.add(new Step(Kind.DATA, 60000, "P102", 60000L, null, script.steps().get(1).event()));
    var sealed = catalog.execute(plan, new Script("s", "c", "e", late, 60000, script.expected()));
    assertEquals("LATE", sealed.trace().get(late.size() - 1).decision());
    assertEquals(script.expected(), sealed.actual());
    for (var invalid : List.of(new Step(Kind.CUTOFF, 60000, "P102", null, 60000L, null),
        new Step(Kind.PROGRESS, 60000, "P102", null, 60001L, null),
        PowerTrialSamples.mark("other", 60000), PowerTrialSamples.mark("P101", 60000),
        new Step(Kind.DATA, 60000, "P101", 60000L, null, script.steps().get(1).event()))) {
      var bad = new ArrayList<>(steps);
      bad.add(invalid);
      assertThrows(GraphException.class, () -> catalog.execute(plan,
          new Script("s", "c", "e", bad, 60000, script.expected())));
    }
  }
}
