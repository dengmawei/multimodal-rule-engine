package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.*;
import java.nio.file.*;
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

  static String directory(String revision, List<String> members) {
    var fields = new TreeMap<String, Object>();
    AlarmPlan.deliveryContract().fields().forEach((key, field) ->
        fields.put(key, Map.of("type", ((ValueType.Primitive) field.type()).name())));
    return write(List.of(Map.of("id", "alarms", "bindingRevision", revision, "kind", "HTTP",
        "spaceId", "plant", "objectId", "U01", "memberIds", members, "fields", fields)));
  }

  /** 仅夹具按已保存修订安装只读材料。目标来自该修订的原图，脚本没有任何目标配置。 */
  static void install(Path root, GraphRef ref, PreparedGraphSnapshot draft, String snapshot, TrialReplay.Script script) {
    var delivery = read(draft.graphJson()).get("alarmDelivery");
    var material = write(Map.of("graphDigest", PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8)).value(),
        "snapshotDigest", snapshot, "validMillis", 45000,
        "targetRevision", delivery == null ? "1" : string(delivery, "bindingRevision"),
        "partitionBytes", 65536, "partitionTimers", 128, "memberBytes", 32768, "memberTimers", 64,
        "scripts", List.of(script)));
    try {
      Files.writeString(root.resolve(TrialCatalog.file(ACTOR, ref)), material, StandardOpenOption.CREATE_NEW);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** 两套用例复用同一受控来源、成员和目录。数据库换池时只重建依赖存储的服务。 */
  static final class Directory {
    final ScenarioPlanningTest.WindowInput data;
    final AtomicReference<String> source;
    final AtomicReference<String> outputs = new AtomicReference<>(directory("8", List.of("P101", "P102")));
    final AtomicReference<String> approvals = new AtomicReference<>("[]");

    Directory(WindowTrialPackages packages) throws InterruptedException {
      data = ScenarioPlanningTest.temperatureInput(ScenarioForms.Kind.ALARM, packages.digests(), "0");
      var snap = data.snapshot().ref();
      var grant = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), "plant", ACTOR.actorId(),
          "U01", "1", data.digest(), snap.revision().value(), snap.contentDigest().value(),
          packages.source().digest(), 1, snap.contentDigest().value(), Long.MAX_VALUE);
      source = new AtomicReference<>(write(List.of(grant)));
    }

    GraphWorkbenchService workbench(WindowTrialPackages packages, GraphDraftStore drafts, GraphSaveStore saves,
                                    GraphRunPreparation preparation) {
      var authority = new GraphSaveCoordinator(saves, packages, Clock.systemUTC());
      var snap = data.snapshot().ref();
      var assets = new GraphPointBindings.Reader() {
        public JsonNode directory(String bearer, Identity space) {
          return AUTH.equals(bearer) && space.equals(snap.spaceId()) ? data.directory() : null;
        }
        public BindingSnapshot read(String bearer, AssetBindingSnapshot.SnapshotRef ref, Duration remaining) {
          return AUTH.equals(bearer) && ref.equals(snap) ? data.snapshot() : null;
        }
      };
      var sources = new WindowSourceDirectory(authority, () -> "[]", source::get, () -> "[]");
      return new GraphWorkbenchService(drafts, saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(assets, () -> "", outputs::get), null,
          () -> write(List.of(Map.of("spaceId", "plant", "bindingDigest", data.digest(), "progress", "VERIFIED_MARKER",
              "reliableCutoff", false, "capabilities", WindowTrialPackages.ALARM_CAPS))), Optional.of(sources), null,
          new WindowPublication(() -> "[]", approvals::get, () -> "[]", preparation));
    }
  }

  @Test void originalAuditAndExplicitDeliveryAreSeparateRevisions() throws Exception {
    try (var packages = WindowTrialPackages.alarm(root)) {
      var rows = new WindowTrialRows();
      var fixture = new Directory(packages);
      var data = fixture.data;
      var snap = data.snapshot().ref();
      var source = fixture.source;
      var outputs = fixture.outputs;
      var current = outputs.get();
      var original = directory("7", List.of("P101", "P102"));
      outputs.set(original);
      var approvals = fixture.approvals;
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var service = fixture.workbench(packages, rows.drafts, rows.saves, preparation);
      var reports = new TrialReplayIT();
      when(reports.permissions.authorizeDebug(AUTH, "plant", true)).thenReturn(ACTOR);
      var catalog = new TrialCatalog(root, preparation, rows.drafts, Optional.of(service));
      var trials = new IsolatedTrials(reports.permissions, catalog, reports.store, Clock.systemUTC());
      var mvc = MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(service, null, null, Optional.empty()),
          new IsolatedTrialController(trials)).build();
      var graph = new AtomicReference<String>();
      var choices = new AtomicInteger();
      var saves = new AtomicInteger();
      var script = AlarmFormTrialIT.interruption();
      var enrolled = new HashSet<GraphRef>();
      var before = new AtomicReference<PreparedGraphSnapshot>();
      var pins = new AtomicReference<Map<String, GraphReferenceProof>>();
      var fixtures = write(Map.of("catalog", packages.catalog(), "scriptJson", write(script)));
      WorkbenchBrowser.run(mvc, "plant", "alarm-delivery-local", fixtures, call -> {
        var path = string(call, "path");
        if (path.endsWith("/isolated-trial-plan")) {
          var draft = rows.drafts.get(ACTOR, graph.get());
          reports.revision = draft.revision();
          var ref = new GraphRef("plant", graph.get(), draft.revision());
          if (enrolled.add(ref)) {
            install(root, ref, draft.snapshot(), snap.contentDigest().value(), script);
            before.set(draft.snapshot());
            pins.set(Map.copyOf(packages.held));
          }
        }
        if (path.endsWith("/output")) {
          assertEquals(before.get(), rows.drafts.get(ACTOR, graph.get()).snapshot());
          assertEquals(pins.get(), packages.held);
        }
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
      var first = new GraphRef("plant", id, "1");
      assertEquals(Set.of(first, ref), enrolled);
      assertEquals(2, reports.reports.size());
      var namespaces = new HashSet<String>();
      for (var evidence : reports.reports.values()) {
        assertTrue(evidence.report().passed());
        assertEquals(script.expected(), evidence.output().actual());
        assertEquals(5, evidence.output().records().size());
        assertTrue(namespaces.add(evidence.output().namespace()));
        assertEquals(PackageDigest.ofBytes(write(script).getBytes(UTF_8)).value(), evidence.scriptDigest());
      }
      var evidence = reports.reports.values().stream()
          .filter(e -> ref.equals(e.report().trial().plan().graph())).findFirst().orElseThrow();
      var trial = evidence.report().trial();
      var trialId = trial.request().requestId();
      var candidate = catalog.current(AUTH, ACTOR, ref);
      var isolated = candidate.plan().compiled();
      assertInstanceOf(AlarmAdmission.IsolatedAlarm.class, isolated);
      assertEquals(trial.plan(), candidate.plan().ref());
      assertEquals("8", candidate.impact().target());
      var savedProof = read(saved.analysisJson());
      assertNotEquals(string(savedProof, "alarmTrialFingerprint"), string(savedProof, "alarmPublicationFingerprint"));
      assertNotEquals(string(savedProof, "alarmPublicationFingerprint"), trial.plan().planFingerprint());
      assertNotEquals(string(savedProof, "alarmTrialFingerprint"), trial.plan().planFingerprint());
      assertNotEquals(isolated.fingerprint().value(), trial.plan().planFingerprint());
      AlarmFormTrialIT.checkReplayBoundaries(catalog, candidate.plan(), script);
      assertEquals(held, packages.held);
      assertEquals(403, assertThrows(GraphException.class,
          () -> service.publication(AUTH, ACTOR, id, rev, false)).status());
      var digest = PackageDigest.ofBytes(saved.graphJson().getBytes(UTF_8));
      approvals.set(write(List.of(new WindowPublication.Grant(ACTOR.tenantId(), ACTOR.orgId(), "plant",
          ACTOR.actorId(), id, "2", data.digest(), snap.contentDigest().value(), digest.value(), Long.MAX_VALUE))));
      // 只核发布候选，不提交发布或运行。即使运行尚未开放，计划也不能丢掉旁路。
      var plan = service.publication(AUTH, ACTOR, id, rev, false).graph().plan();
      assertEquals(plan, isolated.graph());
      assertNotEquals(plan.planFingerprint(), isolated.fingerprint());
      assertNotEquals(plan.planFingerprint().value(), trial.plan().planFingerprint());
      assertEquals("ALARM_DELIVERY_RUNTIME_UNAVAILABLE", assertThrows(IllegalArgumentException.class, () ->
          new OperatorPlanAdmission.Compiled(isolated.space(), isolated.graph(), isolated.partitions(),
              isolated.fingerprint(), List.of())).getMessage());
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
      var other = new ExecutionPlan.HttpReceipt(new Identity("another"), new Revision("8"),
          plan.alarmDelivery().resourceDigest());
      assertEquals("GRAPH_PLAN_TOPOLOGY_MISMATCH", assertThrows(GraphException.class,
          () -> preparation.verifyTrial(ACTOR, id, rev, AlarmPlan.alarm(digest, plan.nodes(), other))).code());
      assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class,
          () -> trials.plan(AUTH, "plant", first)).code());

      // 原号查证和新请求都不能把目录变更前的成功当作当前授权。
      var path = root.resolve(TrialCatalog.file(ACTOR, ref));
      var material = Files.readString(path);
      Files.writeString(path, material.replace("\"targetRevision\":\"8\"", "\"targetRevision\":\"7\""));
      assertEquals("TRIAL_TARGET_MISMATCH", assertThrows(GraphException.class,
          () -> trials.plan(AUTH, "plant", ref)).code());
      Files.writeString(path, material.replace("\"expectedThrough\":3600000", "\"expectedThrough\":3600001"));
      assertEquals("TRIAL_PLAN_MISMATCH", assertThrows(GraphException.class,
          () -> trials.run(AUTH, "plant", id, trial)).code());
      assertEquals("TRIAL_PLAN_MISMATCH", assertThrows(GraphException.class,
          () -> trials.lookup(AUTH, "plant", trialId)).code());
      Files.writeString(path, material);
      outputs.set(directory("8", List.of("P102", "P101")));
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
          () -> trials.run(AUTH, "plant", id, trial)).code());
      outputs.set("[]");
      assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
          () -> trials.lookup(AUTH, "plant", trialId)).code());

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
      assertEquals(2, reports.reports.size());
      outputs.set(current);
      source.set("[]");
      assertEquals(403, assertThrows(GraphException.class, () -> service.applyForm(AUTH, "plant", id, request)).status());
      assertEquals(held, packages.held);
      assertEquals(saved, rows.drafts.get(ACTOR, id).snapshot());
      assertEquals(old, rows.drafts.snapshot(ACTOR, id, new Revision("1")));
    }
  }
}
