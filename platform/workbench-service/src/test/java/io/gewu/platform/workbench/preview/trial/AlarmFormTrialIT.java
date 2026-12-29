package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 内存行、授权目录及脚本均为受控夹具，五个算子由各自的发行 ZIP 发现、解析和执行。 */
class AlarmFormTrialIT {
  @TempDir Path root;
  private static final String SPACE = "plant";
  private static final List<String> MEMBERS = List.of("P101", "P102");

  static Script interruption() {
    var steps = new ArrayList<Step>();
    // 最初的高温在 45 秒到期。只有 50 秒开始的第二段覆盖完整 60 秒。
    for (long at : List.of(0L, 50000L, 80000L, 110000L, 140000L, 170000L)) {
      for (var member : MEMBERS) {
        var event = write(Map.of("timestamp", at, "deviceId", "d" + member,
            "properties", Map.of("temperature", at < 170000 ? 90 : 80)));
        steps.add(new Step(Kind.DATA, at, member, at, null, event));
      }
      for (var member : MEMBERS) steps.add(new Step(Kind.PROGRESS, at + 1, member, null, at + 1, null));
      if (at == 80000 || at == 170000) steps.add(new Step(Kind.RESTART, at + 2, null, null, null, null));
    }
    for (var member : MEMBERS) steps.add(new Step(Kind.PROGRESS, 3600000, member, null, 3600000L, null));
    return new Script("temperatures", "interrupt", "alarm-hour", steps, 3600000, List.of(
        new Value(110000, "TRIGGERED"), new Value(200000, "RECOVERED"),
        new Value(3600000, "groups=UNAVAILABLE/MISSING_OBJECT,recoveries=1/COMPLETE,transitions=2/COMPLETE,triggers=1/COMPLETE")));
  }

  private static Script variant(Script original, List<Step> steps) {
    return new Script(original.sampleVersion(), original.clockScriptId(), original.expectationId(),
        steps, original.expectedThrough(), original.expected());
  }

  private static void checkReplayBoundaries(TrialCatalog catalog, TrialPlan plan, Script script) throws Exception {
    // 少一个成员的进度不能封窗。进度完整但一直缺员时，不能把单泵高温解释成整组触发。
    var waiting = catalog.execute(plan, variant(script, script.steps().stream()
        .filter(s -> s.kind() != Kind.PROGRESS || !"P102".equals(s.source())).toList()));
    assertEquals("WAITING", waiting.status());
    assertTrue(waiting.records().isEmpty());
    var missing = catalog.execute(plan, variant(script, script.steps().stream()
        .filter(s -> s.kind() != Kind.DATA || !"P102".equals(s.source())).toList()));
    assertEquals("FAILED", missing.status());
    assertTrue(missing.actual().isEmpty());
    assertTrue(missing.records().isEmpty());
    assertNotEquals(waiting.namespace(), missing.namespace());

    var first = script.steps().get(0);
    var spoof = new Step(Kind.DATA, 0, "P102", 0L, null, first.event());
    assertEquals("TRIAL_SOURCE_MISMATCH", assertThrows(GraphException.class, () ->
        catalog.execute(plan, variant(script, List.of(spoof)))).code());
    var cutoff = new Step(Kind.CUTOFF, 5, "P101", null, 5L, null);
    assertEquals("TRIAL_CLOCK_MISMATCH", assertThrows(GraphException.class, () ->
        catalog.execute(plan, variant(script, List.of(cutoff)))).code());
    var future = new Step(Kind.PROGRESS, 5, "P101", null, 6L, null);
    assertEquals("TRIAL_BOUNDARY_INVALID", assertThrows(GraphException.class, () ->
        catalog.execute(plan, variant(script, List.of(future)))).code());
  }

  @Test void savedAlarmRunsToCountWithoutPublication() throws Exception {
    try (var packages = WindowTrialPackages.alarm(root)) {
      var rows = new WindowTrialRows();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var data = ScenarioPlanningTest.temperatureInput(ScenarioForms.Kind.ALARM, packages.digests(), "0");
      var snap = data.snapshot().ref();
      var assets = new GraphPointBindings.Reader() {
        public JsonNode directory(String bearer, Identity space) { return data.directory(); }
        public BindingSnapshot read(String bearer, AssetBindingSnapshot.SnapshotRef ref, Duration remaining) {
          assertEquals(snap, ref);
          return data.snapshot();
        }
      };
      var grant = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), SPACE, ACTOR.actorId(),
          "U01", "1", data.digest(), snap.revision().value(), snap.contentDigest().value(),
          packages.source().digest(), 1, snap.contentDigest().value(), Long.MAX_VALUE);
      var enabled = new java.util.concurrent.atomic.AtomicBoolean(true);
      var directory = new WindowSourceDirectory(authority, () -> "[]",
          () -> enabled.get() ? write(List.of(grant)) : "[]", () -> "[]");
      var progress = new java.util.concurrent.atomic.AtomicBoolean(true);
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75), new GraphPointBindings(assets),
          null, () -> write(List.of(Map.of("spaceId", SPACE, "bindingDigest", data.digest(),
              "progress", progress.get() ? "VERIFIED_MARKER" : "NONE", "reliableCutoff", false,
              "capabilities", WindowTrialPackages.ALARM_CAPS))), Optional.of(directory));
      var created = service.create(AUTH, SPACE, "create", "机组告警");
      var graph = created.graphId();
      var form = service.applyForm(AUTH, SPACE, graph, data.request());
      assertTrue(form.diagnostics().isEmpty());
      var edit = form.edit();
      var draft = input(edit.saveId(), edit.expectedRevision(), edit.title(), edit.graphJson(), edit.editorStateJson());
      assertEquals(5, draft.graph().nodes().size());
      var saved = service.save(AUTH, SPACE, graph, draft);
      assertEquals("COMMITTED", saved.phase());
      var revision = new Revision(saved.resultRevision());
      var original = rows.drafts.snapshot(ACTOR, graph, revision);
      assertEquals("PARTIAL", original.analysisState(), original::analysisJson);
      var savedProof = GraphDocuments.read(original.analysisJson());
      assertTrue(savedProof.hasNonNull("alarmTrialFingerprint"));
      assertTrue(savedProof.hasNonNull("alarmPublicationFingerprint"));
      assertNotEquals(savedProof.get("alarmTrialFingerprint"), savedProof.get("alarmPublicationFingerprint"));
      var view = service.revision(AUTH, SPACE, graph, revision).analysis();
      assertFalse(view.has("alarmTrialFingerprint") || view.has("alarmPublicationFingerprint"));
      assertFalse(view.hasNonNull("plan"));
      var held = Map.copyOf(packages.held);
      assertEquals(5, held.size());

      var reports = new TrialReplayIT();
      when(reports.permissions.authorizeDebug(AUTH, SPACE, true)).thenReturn(ACTOR);
      var catalog = new TrialCatalog(root, preparation, rows.drafts, Optional.of(service));
      var trials = new IsolatedTrials(reports.permissions, catalog, reports.store, Clock.systemUTC());
      var ref = new GraphRef(SPACE, graph, revision.value());
      var script = interruption();
      var digest = PackageDigest.ofBytes(original.graphJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      var material = write(Map.of(
          "graphDigest", digest.value(), "snapshotDigest", snap.contentDigest().value(), "validMillis", 45000,
          "targetRevision", "1", "partitionBytes", 65536, "partitionTimers", 128,
          "memberBytes", 32768, "memberTimers", 64, "scripts", List.of(script)));
      Files.writeString(root.resolve(TrialCatalog.file(ACTOR, ref)), material);
      var plan = trials.plan(AUTH, SPACE, ref).plan();
      assertNotEquals(savedProof.get("alarmPublicationFingerprint").asString(), plan.planFingerprint());
      assertEquals(packages.digests().get("statistics.event-count"), plan.packageDigest());
      var trial = new Trial(new RequestRef(Action.TRIAL, ref, "trial-alarm"), plan, script.sampleVersion(),
          script.clockScriptId(), script.expectationId(), "ISOLATED");
      var report = trials.run(AUTH, SPACE, graph, trial);
      var result = trials.lookup(AUTH, SPACE, "trial-alarm").output();
      assertEquals(script.expected(), result.actual());
      assertEquals(5, result.records().size());
      assertTrue(report.passed());
      assertEquals(report, trials.run(AUTH, SPACE, graph, trial));
      assertEquals(original, rows.drafts.snapshot(ACTOR, graph, revision));
      assertEquals(held, packages.held);
      assertEquals(1, reports.reports.size());
      var checked = service.recheckScenarioTrial(AUTH, ACTOR, graph, revision, original);
      var candidate = ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation, material, false);
      assertEquals(plan, candidate.plan().ref());
      checkReplayBoundaries(catalog, candidate.plan(), script);
      var otherSnapshot = material.replace(snap.contentDigest().value(), digest.value());
      assertEquals("TRIAL_LAYOUT_MISMATCH", assertThrows(GraphException.class, () ->
          ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation, otherSnapshot, false)).code());
      var changed = ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation,
          material.replace("interrupt", "changed"), false);
      assertNotEquals(plan.planFingerprint(), changed.plan().ref().planFingerprint());
      packages.held.clear();
      assertEquals("GRAPH_PLAN_PACKAGE_UNPROTECTED", assertThrows(GraphException.class, () ->
          ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation, material, false)).code());
      packages.held.putAll(held);
      assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, new GraphRef(SPACE, graph, "0"))).code());
      enabled.set(false);
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, ref)).code());
      enabled.set(true);
      progress.set(false);
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, ref)).code());
      assertEquals(1, reports.reports.size());
      assertEquals(original, rows.drafts.snapshot(ACTOR, graph, revision));
    }
  }
}
