package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.ACTOR;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.AUTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/** 目录和存储使用隔离夹具。页面向原工作台申请建图，五个包来自发行件，没有正式发送器或运行提交器。 */
class AlarmDeliveryIT {
  @TempDir Path root;

  private static String directory(String revision, List<String> members) {
    var fields = new TreeMap<String, Object>();
    AlarmPlan.deliveryContract().fields().forEach((key, field) ->
        fields.put(key, Map.of("type", ((ValueType.Primitive) field.type()).name())));
    return write(List.of(Map.of("id", "alarms", "bindingRevision", revision, "kind", "HTTP",
        "spaceId", "plant", "objectId", "U01", "memberIds", members, "fields", fields)));
  }

  @Test void originalAuditAndExplicitDeliveryAreSeparateRevisions() throws Exception {
    try (var packages = WindowTrialPackages.alarm(root)) {
      var rows = new WindowTrialRows();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var data = ScenarioPlanningTest.temperatureInput(ScenarioForms.Kind.ALARM, packages.digests(), "0");
      var snap = data.snapshot().ref();
      var assets = new GraphPointBindings.Reader() {
        public JsonNode directory(String bearer, Identity space) {
          return AUTH.equals(bearer) && space.equals(snap.spaceId()) ? data.directory() : null;
        }
        public BindingSnapshot read(String bearer, AssetBindingSnapshot.SnapshotRef ref, Duration remaining) {
          return AUTH.equals(bearer) && ref.equals(snap) ? data.snapshot() : null;
        }
      };
      var grant = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), "plant", ACTOR.actorId(),
          "U01", "1", data.digest(), snap.revision().value(), snap.contentDigest().value(),
          packages.source().digest(), 1, snap.contentDigest().value(), Long.MAX_VALUE);
      var source = new AtomicReference<>(write(List.of(grant)));
      var sources = new WindowSourceDirectory(authority, () -> "[]", source::get, () -> "[]");
      var members = List.of("P101", "P102");
      var original = directory("7", members);
      var current = directory("8", members);
      var outputs = new AtomicReference<>(original);
      var approvals = new AtomicReference<>("[]");
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(assets, () -> "", outputs::get), null,
          () -> write(List.of(Map.of("spaceId", "plant", "bindingDigest", data.digest(), "progress", "VERIFIED_MARKER",
              "reliableCutoff", false, "capabilities", WindowTrialPackages.ALARM_CAPS))), Optional.of(sources), null,
          new WindowPublication(() -> "[]", approvals::get, () -> "[]", preparation));
      var reports = new TrialReplayIT();
      when(reports.permissions.authorizeDebug(AUTH, "plant", true)).thenReturn(ACTOR);
      var trials = new IsolatedTrials(reports.permissions,
          new TrialCatalog(root, preparation, rows.drafts, Optional.of(service)), reports.store, Clock.systemUTC());
      var mvc = MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(service, null, null, Optional.empty()),
          new IsolatedTrialController(trials)).build();
      var graph = new AtomicReference<String>();
      var choices = new AtomicInteger();
      var saves = new AtomicInteger();
      WorkbenchBrowser.run(mvc, "plant", "alarm-delivery-local", write(packages.catalog()), call -> {
        var path = string(call, "path");
        if (path.endsWith("/output-targets")) outputs.set(saves.get() < 2 ? original : current);
        if (path.endsWith("/scenario-forms") && call.path("body").has("alarmTarget")) {
          switch (choices.incrementAndGet()) {
            case 1 -> outputs.set("[]");
            case 2 -> outputs.set(current);
          }
        }
        if (path.endsWith("/saves")) {
          graph.set(path.split("/")[6]);
          // 目标版本不动，只变更目录正文。旧摘要不能随新正文进入保存。
          if (saves.incrementAndGet() == 2) outputs.set(directory("7", List.of("P102", "P101")));
        }
      });
      assertEquals(4, choices.get());
      assertEquals(3, saves.get());
      var id = graph.get();
      var rev = new Revision("2");
      var old = rows.drafts.snapshot(ACTOR, id, new Revision("1"));
      var saved = rows.drafts.snapshot(ACTOR, id, rev);
      assertEquals("PARTIAL", saved.analysisState());
      assertEquals(saved.graphJson(), service.get(AUTH, "plant", id).graphJson());
      assertEquals(saved.editorStateJson(), service.revision(AUTH, "plant", id, rev).editorStateJson());
      var tree = (ObjectNode) read(saved.graphJson());
      var delivery = tree.get("alarmDelivery");
      tree.remove("alarmDelivery");
      assertEquals(old.graphJson(), write(tree));
      assertEquals("8", string(delivery, "bindingRevision"));
      assertEquals("alarms", string(delivery, "targetId"));
      var request = (ObjectNode) data.request().deepCopy();
      request.put("saveId", "rebuild").put("expectedRevision", "2");
      request.putObject("template").put("graphId", id).put("revision", "2");
      var plain = service.applyForm(AUTH, "plant", id, request).edit();
      assertEquals(old.graphJson(), plain.graphJson());
      assertTrue(read(plain.editorStateJson()).at("/scenarioPlan/targets").isEmpty());
      var selected = request.putObject("alarmTarget").put("id", "alarms").put("bindingRevision", "8");
      var directed = service.applyForm(AUTH, "plant", id, request).edit();
      assertEquals(saved.graphJson(), directed.graphJson());
      var draft = input("new", "2", directed.title(), directed.graphJson(), directed.editorStateJson());
      assertThrows(IllegalArgumentException.class, () -> input("bad", "2", plain.title(),
          directed.graphJson(), plain.editorStateJson()));
      var oneSided = input("one-sided", "2", plain.title(), plain.graphJson(), directed.editorStateJson());
      assertEquals("ALARM_TARGET_MISMATCH", assertThrows(GraphException.class,
          () -> service.preview(AUTH, "plant", id, oneSided)).code());
      assertEquals("ALARM_TARGET_MISMATCH", assertThrows(GraphException.class,
          () -> service.save(AUTH, "plant", id, oneSided)).code());
      for (var malformed : List.of(directed.graphJson().replace("mapping.in", "other.in"),
          directed.graphJson().replace("DISCARD_AUDITED", "HTTP_RECEIPT"),
          directed.graphJson().replace("resourceDigest", "address"))) {
        assertThrows(IllegalArgumentException.class, () ->
            input("bad", "2", plain.title(), malformed, directed.editorStateJson()));
      }
      selected.put("resourceDigest", string(delivery, "resourceDigest"));
      assertThrows(IllegalArgumentException.class, () -> service.applyForm(AUTH, "plant", id, request));
      selected.remove("resourceDigest");
      var ref = new GraphRef("plant", id, "2");
      var held = Map.copyOf(packages.held);
      assertEquals("ALARM_DELIVERY_RUNTIME_UNAVAILABLE", assertThrows(GraphException.class,
          () -> trials.plan(AUTH, "plant", ref)).code());
      assertTrue(reports.reports.isEmpty());
      assertEquals(held, packages.held);
      assertEquals(403, assertThrows(GraphException.class,
          () -> service.publication(AUTH, ACTOR, id, rev, false)).status());
      var digest = PackageDigest.ofBytes(saved.graphJson().getBytes(UTF_8));
      approvals.set(write(List.of(new WindowPublication.Grant(ACTOR.tenantId(), ACTOR.orgId(), "plant",
          ACTOR.actorId(), id, "2", data.digest(), snap.contentDigest().value(), digest.value(), Long.MAX_VALUE))));
      // 只核发布候选，不提交发布或运行。即使运行尚未开放，计划也不能丢掉旁路。
      var plan = service.publication(AUTH, ACTOR, id, rev, false).graph().plan();
      assertEquals(plan, ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(plan)));
      assertEquals("alarms", plan.alarmDelivery().targetId().value());
      assertEquals("8", plan.alarmDelivery().bindingRevision().value());
      assertEquals(string(delivery, "resourceDigest"), plan.alarmDelivery().resourceDigest().value());
      assertEquals(4, plan.exchanges().size());
      assertEquals("count", plan.terminals().get(0).output().nodeId().value());
      var stripped = AlarmPlan.alarm(digest, plan.nodes());
      assertNotEquals(stripped.planFingerprint(), plan.planFingerprint());
      assertEquals("ALARM_DELIVERY_RUNTIME_UNAVAILABLE",
          assertThrows(IllegalArgumentException.class, () -> AlarmPlan.verify(plan)).getMessage());
      assertEquals("GRAPH_PLAN_TOPOLOGY_MISMATCH", assertThrows(GraphException.class,
          () -> preparation.verifyTrial(ACTOR, id, rev, stripped)).code());

      for (var denied : List.of("[]", current.replace("plant", "other"), current.replace("U01", "U02"),
          current.replace("P102", "P103"), current.replace("evidenceId", "partial"),
          current.replace("TIMESTAMP", "STRING"))) {
        outputs.set(denied);
        assertEquals(403, assertThrows(GraphException.class, () -> service.applyForm(AUTH, "plant", id, request)).status());
        assertEquals("BLOCKED", service.preview(AUTH, "plant", id, draft).scenario().status());
      }
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
          () -> service.publication(AUTH, ACTOR, id, rev, false)).code());
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
          () -> trials.plan(AUTH, "plant", ref)).code());
      assertTrue(reports.reports.isEmpty());
      outputs.set(current);
      source.set("[]");
      assertEquals(403, assertThrows(GraphException.class, () -> service.applyForm(AUTH, "plant", id, request)).status());
      assertEquals(held, packages.held);
      assertEquals(saved, rows.drafts.get(ACTOR, id).snapshot());
      assertEquals(old, rows.drafts.snapshot(ACTOR, id, new Revision("1")));
    }
  }
}
