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
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅替代目录、授权和存储。原报经正式表底包和差值包后分别进入报告包的两个视图。 */
class MeterFormTrialIT {
  @TempDir Path root;
  static final String SPACE = "plant", POINT = "P101.reading";
  static final long HALF = 43200000L, DAY = 86400000L;

  static Step reading(int index) {
    return reading(index * 1800000L, 100 + index, "s" + index, index == 0 ? "" : "s" + (index - 1));
  }

  static Step reading(long at, double amount, String sample, String previous) {
    var event = write(Map.of("timestamp", at, "deviceId", "dP101", "properties", Map.of(
        "reading", amount, "meter", "meter1", "rollovers", "0", "sampleId", sample,
        "previousSample", previous)));
    return new Step(Kind.DATA, at, POINT, at, null, event);
  }

  static Step cutoff(String branch, long through, long at) {
    return new Step(Kind.CUTOFF, at, branch + ":" + POINT, null, through, null);
  }

  static List<Step> steps() {
    var steps = new ArrayList<Step>();
    for (int i = 0; i <= 48; i++) {
      var row = reading(i);
      steps.add(row);
      long progress = row.atMillis() + 1;
      steps.add(new Step(Kind.PROGRESS, progress, POINT, null, progress, null));
      if (i == 24) {
        steps.add(cutoff("shift", HALF, progress));
        steps.add(new Step(Kind.RESTART, progress, null, null, null, null));
      }
    }
    steps.add(cutoff("day", DAY, DAY + 1));
    steps.add(cutoff("shift", DAY, DAY + 2));
    return steps;
  }

  static Script script(List<Step> steps) {
    return new Script("reading", "meter-clock", "meter-output", steps, DAY, List.of(
        new Value(HALF, "SHIFT|P101.reading|0|43200000|COMPLETE|24|24"),
        new Value(DAY, "NATURAL_DAY|P101.reading|0|86400000|COMPLETE|48|48"),
        new Value(DAY, "SHIFT|P101.reading|43200000|86400000|COMPLETE|24|24")));
  }

  private static void checkBoundaries(TrialCatalog catalog, TrialPlan plan) throws Exception {
    // 日报已经定稿也不能代班报提交。即使墙钟再推进一天，末班仍应等待自己的截止。
    var open = steps();
    open.remove(open.size() - 1);
    open.add(new Step(Kind.CLOCK, 2 * DAY, null, null, null, null));
    var waiting = catalog.execute(plan, script(open));
    assertEquals("WAITING", waiting.status());
    assertEquals(script(open).expected().subList(0, 2), waiting.actual());

    // 右端未到不能以累计表底补齐。日报保留已知量，缺口所在的晚班不影响已结早班。
    var missing = steps();
    missing.remove(reading(48));
    var partial = catalog.execute(plan, script(missing));
    assertEquals("FAILED", partial.status());
    assertEquals(List.of(script(open).expected().get(0),
        new Value(DAY, "NATURAL_DAY|P101.reading|0|86400000|PARTIAL|47|UNAVAILABLE"),
        new Value(DAY, "SHIFT|P101.reading|43200000|86400000|PARTIAL|23|UNAVAILABLE")), partial.actual());
    assertNotEquals(waiting.namespace(), partial.namespace());
    assertTrue(partial.records().stream().anyMatch(record -> record.contains("MISSING_RIGHT_ENDPOINT")));

    // 缺失整次采样且超过最大间隔时，两支都应保留未知依据。
    var cross = steps();
    cross.remove(reading(24));
    cross.remove(cutoff("shift", HALF, HALF + 1));
    cross.add(cross.size() - 2, cutoff("shift", HALF, DAY + 1));
    var gap = catalog.execute(plan, script(cross));
    assertTrue(gap.records().stream().anyMatch(record -> record.contains("GAP_EXCEEDED")));
    assertEquals("FAILED", gap.status());

    // 两个可信端点跨正午，间隔未超限。两班都不能拆分非零量，日报仍可直接确认原段。
    var split = steps();
    int middle = split.indexOf(reading(24));
    split.set(middle, reading(HALF - 900000, 123.5, "left", "s23"));
    split.remove(cutoff("shift", HALF, HALF + 1));
    int next = split.indexOf(reading(25));
    split.set(next, reading(HALF + 1800000, 125, "s25", "right"));
    split.add(next, reading(HALF + 900000, 124.5, "right", "left"));
    split.add(split.size() - 2, cutoff("shift", HALF, DAY + 1));
    var separated = catalog.execute(plan, script(split));
    assertEquals(List.of(new Value(HALF, "SHIFT|P101.reading|0|43200000|PARTIAL|23.5|UNAVAILABLE"),
        script(open).expected().get(1),
        new Value(DAY, "SHIFT|P101.reading|43200000|86400000|PARTIAL|23.5|UNAVAILABLE")), separated.actual());
    assertTrue(separated.records().stream().anyMatch(record -> record.contains("UNALLOCATED")));

    for (var bad : List.of(cutoff("day", HALF, HALF + 1), cutoff("shift", DAY, HALF + 1),
        cutoff("shift", HALF - 1, HALF + 1))) {
      var altered = steps();
      altered.set(altered.indexOf(cutoff("shift", HALF, HALF + 1)), bad);
      assertEquals("TRIAL_BOUNDARY_INVALID", assertThrows(GraphException.class, () ->
          catalog.execute(plan, script(altered))).code());
    }
    var wrongLane = new Step(Kind.PROGRESS, 1, "day:" + POINT, null, 1L, null);
    assertEquals("TRIAL_SOURCE_MISMATCH", assertThrows(GraphException.class, () ->
        catalog.execute(plan, script(List.of(wrongLane)))).code());
    var raw = reading(0);
    var spoof = new Step(Kind.DATA, 0, POINT, 0L, null, raw.event().replace("dP101", "dP102"));
    assertEquals("BINDING_MISSING", assertThrows(PointContractException.class, () ->
        catalog.execute(plan, script(List.of(spoof)))).code());
  }

  @Test void savedMeterUsesIndependentClosures() throws Exception {
    try (var packages = WindowTrialPackages.meter(root)) {
      var rows = new WindowTrialRows();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var data = ScenarioPlanningTest.meterInput(packages.digests(), "0");
      var snap = data.snapshot().ref();
      var grant = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), SPACE, ACTOR.actorId(),
          "U01", "1", data.digest(), snap.revision().value(), snap.contentDigest().value(),
          packages.source().digest(), 1, snap.contentDigest().value(), Long.MAX_VALUE);
      var enabled = new AtomicBoolean(true);
      var directory = new WindowSourceDirectory(authority, () -> "[]", () -> "[]",
          () -> enabled.get() ? write(List.of(grant)) : "[]");
      var reliable = new AtomicBoolean(true);
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75), new GraphPointBindings(data.reader()),
          null, () -> write(List.of(Map.of("spaceId", SPACE, "bindingDigest", data.digest(),
              "progress", "VERIFIED_MARKER", "reliableCutoff", reliable.get(),
              "capabilities", WindowTrialPackages.METER_CAPS))), Optional.of(directory));
      var graph = service.create(AUTH, SPACE, "create", "表底班次及自然日").graphId();
      var form = service.applyForm(AUTH, SPACE, graph, data.request());
      assertTrue(form.diagnostics().isEmpty());
      var edit = form.edit();
      var draft = input(edit.saveId(), edit.expectedRevision(), edit.title(), edit.graphJson(), edit.editorStateJson());
      assertEquals(4, draft.graph().nodes().size());
      assertEquals(2, draft.terminals().size());
      var saved = service.save(AUTH, SPACE, graph, draft);
      assertEquals("COMMITTED", saved.phase());
      var revision = new Revision(saved.resultRevision());
      var original = rows.drafts.snapshot(ACTOR, graph, revision);
      assertEquals("PARTIAL", original.analysisState());
      var held = Map.copyOf(packages.held);
      assertEquals(3, held.size());

      var reports = new TrialReplayIT();
      when(reports.permissions.authorizeDebug(AUTH, SPACE, true)).thenReturn(ACTOR);
      var catalog = new TrialCatalog(root, preparation, rows.drafts, Optional.of(service));
      var trials = new IsolatedTrials(reports.permissions, catalog, reports.store, Clock.systemUTC());
      var ref = new GraphRef(SPACE, graph, revision.value());
      var script = script(steps());
      var digest = PackageDigest.ofBytes(original.graphJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      var material = write(Map.of("graphDigest", digest.value(), "snapshotDigest", snap.contentDigest().value(),
          "calendarDigest", data.calendarDigest(), "scopeDigest", data.scopeDigest(), "targetRevision", "1",
          "partitionBytes", 1048576, "partitionTimers", 128, "memberBytes", 524288, "memberTimers", 64,
          "scripts", List.of(script)));
      Files.writeString(root.resolve(TrialCatalog.file(ACTOR, ref)), material);
      var plan = trials.plan(AUTH, SPACE, ref).plan();
      assertEquals(packages.digests().get("gewu.industrial.interval-report"), plan.packageDigest());
      var proof = GraphDocuments.read(original.analysisJson());
      assertTrue(proof.hasNonNull("meterTrialFingerprint"));
      assertNotEquals(proof.get("meterPublicationFingerprint"), proof.get("meterTrialFingerprint"));
      assertNotEquals(proof.get("meterPublicationFingerprint").asString(), plan.planFingerprint());
      var view = service.revision(AUTH, SPACE, graph, revision).analysis();
      assertFalse(view.has("meterTrialFingerprint") || view.has("meterPublicationFingerprint") || view.hasNonNull("plan"));
      var trial = new Trial(new RequestRef(Action.TRIAL, ref, "trial-meter"), plan, script.sampleVersion(),
          script.clockScriptId(), script.expectationId(), "ISOLATED");
      var report = trials.run(AUTH, SPACE, graph, trial);
      var result = trials.lookup(AUTH, SPACE, "trial-meter").output();
      assertEquals(script.expected(), result.actual());
      assertTrue(report.passed());
      assertEquals(report, trials.run(AUTH, SPACE, graph, trial));
      assertEquals(1, reports.reports.size());
      assertEquals(original, rows.drafts.snapshot(ACTOR, graph, revision));
      assertEquals(held, packages.held);
      var checked = service.recheckScenarioTrial(AUTH, ACTOR, graph, revision, original);
      var candidate = ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation, material, true);
      assertEquals(plan, candidate.plan().ref());
      checkBoundaries(catalog, candidate.plan());
      for (var wrong : List.of(data.scopeDigest(), data.calendarDigest(), snap.contentDigest().value())) {
        assertEquals("TRIAL_LAYOUT_MISMATCH", assertThrows(GraphException.class, () ->
            ScenarioTrialBundle.prepare(ACTOR, ref, original, checked, preparation,
                material.replace(wrong, digest.value()), true)).code());
      }
      assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, new GraphRef(SPACE, graph, "0"))).code());
      reliable.set(false);
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, ref)).code());
      enabled.set(false);
      reliable.set(true);
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class, () ->
          trials.plan(AUTH, SPACE, ref)).code());
      assertEquals(1, reports.reports.size());
      assertEquals(original, rows.drafts.snapshot(ACTOR, graph, revision));
    }
  }
}
