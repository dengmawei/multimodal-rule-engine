package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.api.RunPreparationController;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 原图持有包引用，来源与发布授权分别由目录持有。测试仅替代数据库和外部目录。 */
class PowerPublicationIT {
  @TempDir Path root;

  static final class Host implements GraphPointBindings.Reader {
    ScenarioPlanningTest.PowerInput data;

    public JsonNode directory(String bearer, Identity space) {
      return AUTH.equals(bearer) && data.snapshot().ref().spaceId().equals(space) ? data.directory() : null;
    }

    public BindingSnapshot read(String bearer, AssetBindingSnapshot.SnapshotRef ref, Duration remaining) {
      return AUTH.equals(bearer) && data.snapshot().ref().equals(ref) ? data.snapshot() : null;
    }

    String grants() {
      return write(List.of(Map.of("spaceId", ACTOR.spaceId(), "bindingDigest", data.digest(),
          "progress", "VERIFIED_MARKER", "reliableCutoff", false, "capabilities", TrialPlan.CAPS)));
    }
  }

  static JsonNode output() {
    return read("""
        {"id":"energy","spaceId":"plant","objectId":"U01","bindingRevision":"7","kind":"HTTP",
         "memberIds":["P101","P102"],"fields":{
         "field":{"type":"STRING"},"direction":{"type":"STRING"},"start":{"type":"TIMESTAMP"},
         "end":{"type":"TIMESTAMP"},"sampleId":{"type":"STRING"},"sampleTime":{"type":"TIMESTAMP"},
         "validUntil":{"type":"TIMESTAMP"},"coveredMillis":{"type":"INT64"},"missingMillis":{"type":"INT64"},
         "quality":{"type":"STRING"},"reason":{"type":"STRING"},"area":{"type":"DECIMAL:38:6","unit":"kW*ms"},
         "confirmed":{"type":"DECIMAL:30:6","unit":"kWh"},"full":{"type":"DECIMAL:30:6","unit":"kWh"}}}
        """);
  }

  static WindowSourceDirectory.PowerGrant powerGrant(WindowTrialPackages packages, ScenarioPlanningTest.PowerInput data) {
    var ref = data.snapshot().ref();
    var source = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(), ACTOR.actorId(),
        "U01", "1", data.digest(), ref.revision().value(), ref.contentDigest().value(),
        packages.digests().get("gewu.industrial.power-reading"), 1, ref.contentDigest().value(), Long.MAX_VALUE);
    return new WindowSourceDirectory.PowerGrant(source, PowerSource.Evidence.MEASURED_GOOD,
        15000, packages.digests().get("gewu.industrial.power-integral"), 1);
  }

  @Test void publishesOnlyTheAuthorizedMinuteRevision() throws Exception {
    verifyRevision(false);
  }

  @Test void publishesOnlyAnExplicitReceiptTerminal() throws Exception {
    verifyRevision(true);
  }

  private void verifyRevision(boolean http) throws Exception {
    try (var packages = new WindowTrialPackages(root, false, Path.of("../operator-examples/power-integral/target/packages"))) {
      var rows = new WindowTrialRows();
      var host = new Host();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var sources = new AtomicReference<>("[]");
      var approvals = new AtomicReference<>("[]");
      var outputs = new AtomicReference<>("[]");
      var directory = new WindowSourceDirectory(authority, () -> "[]", () -> "[]", () -> "[]", sources::get);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(host, () -> "", outputs::get), null, host::grants, Optional.of(directory), null,
          new WindowPublication(() -> "[]", () -> "[]", () -> "[]", approvals::get, preparation));
      var created = service.create(AUTH, "plant", "new-power", "空白");
      var graph = created.graphId();
      var data = host.data = ScenarioPlanningTest.powerInput(packages.digests(), created.resultRevision());
      var ref = data.snapshot().ref();
      var grant = powerGrant(packages, data);
      var source = grant.source();
      sources.set(write(List.of(grant)));
      var form = service.applyForm(AUTH, "plant", graph, data.request());
      assertTrue(form.diagnostics().isEmpty(), form::toString);
      var edit = form.edit();
      var tree = read(edit.graphJson());
      assertEquals(2, tree.path("nodes").size());
      var integral = (ObjectNode) tree.path("nodes").get(0);
      assertEquals("integral", string(integral, "nodeId"));
      assertEquals(1800000, read(string(integral, "configJson")).path("periodMillis").asInt());
      var original = input("save", created.resultRevision(), edit.title(), edit.graphJson(), edit.editorStateJson());
      assertEquals("BLOCKED", service.preview(AUTH, "plant", graph, original).scenario().status());

      integral.put("configJson", write(Map.of("direction", "IMPORT", "field", "power",
          "periodMillis", 60000, "offsetMillis", 0, "validForMillis", 15000)));
      var audit = input("save", created.resultRevision(), edit.title(), write(tree), edit.editorStateJson());
      var row = output();
      var allowed = write(List.of(row));
      DraftInput minute;
      if (http) {
        var select = (ObjectNode) data.request().deepCopy();
        var choice = select.putObject("powerTarget").put("id", "energy").put("bindingRevision", "7");
        for (var denied : List.of("[]", allowed.replace("U01", "U02"), allowed.replace("plant", "other"),
            allowed.replace("quality", "note"), allowed.replace("full", "partial"))) {
          outputs.set(denied);
          assertEquals("POWER_TARGET_UNAPPROVED", assertThrows(GraphException.class,
              () -> service.applyForm(AUTH, "plant", graph, select)).code());
        }
        outputs.set(allowed);
        assertEquals(List.of(row), List.copyOf(service.outputTargets(AUTH, "plant")));
        var empty = (ObjectNode) select.deepCopy();
        empty.putNull("powerTarget");
        assertThrows(IllegalArgumentException.class, () -> service.applyForm(AUTH, "plant", graph, empty));
        choice.put("id", "");
        assertThrows(IllegalArgumentException.class, () -> service.applyForm(AUTH, "plant", graph, select));
        choice.put("id", "energy");
        choice.put("bindingRevision", "8");
        assertEquals("POWER_TARGET_VERSION_CHANGED", assertThrows(GraphException.class,
            () -> service.applyForm(AUTH, "plant", graph, select)).code());
        choice.put("bindingRevision", "7").put("resourceDigest", data.digest());
        assertThrows(IllegalArgumentException.class, () -> service.applyForm(AUTH, "plant", graph, select));
        choice.remove("resourceDigest");
        var selected = service.applyForm(AUTH, "plant", graph, select).edit();
        assertEquals(edit.graphJson(), service.applyForm(AUTH, "plant", graph, data.request()).edit().graphJson());
        var bound = read(selected.graphJson());
        ((ObjectNode) bound.path("nodes").get(0)).put("configJson", string(integral, "configJson"));
        minute = input("save", selected.expectedRevision(), selected.title(), write(bound), selected.editorStateJson());
      } else minute = audit;
      var receiptTarget = minute.terminals().get(0).receipt();
      if (http) {
        assertNotNull(receiptTarget);
        var pending = minute;
        outputs.set(allowed.replace("P101\",\"P102", "P102\",\"P101"));
        assertEquals("GRAPH_CONFIGURATION_NOT_ADMITTED", assertThrows(GraphException.class,
            () -> service.save(AUTH, "plant", graph, pending)).code());
        for (var denied : List.of("[]", allowed.replace("energy", "other"), allowed.replace("P102", "P103"),
            allowed.replace("kWh", "Wh"), allowed.replace("\"7\"", "\"8\""))) {
          outputs.set(denied);
          assertEquals("BLOCKED", service.preview(AUTH, "plant", graph, minute).scenario().status());
        }
      }
      outputs.set(allowed);
      sources.set(write(List.of(grant)).replace(source.packageDigest(), grant.integralDigest()));
      assertEquals("BLOCKED", service.preview(AUTH, "plant", graph, minute).scenario().status());
      sources.set(write(List.of(grant)).replace(ACTOR.actorId(), "another"));
      assertEquals(403, assertThrows(GraphException.class,
          () -> service.preview(AUTH, "plant", graph, minute)).status());
      sources.set(write(List.of(new WindowSourceDirectory.PowerGrant(source, grant.evidence(),
          15001, grant.integralDigest(), 1))));
      assertEquals("BLOCKED", service.preview(AUTH, "plant", graph, minute).scenario().status());
      sources.set(write(List.of(new WindowSourceDirectory.PowerGrant(source, grant.evidence(),
          15000, grant.integralDigest(), 2))));
      assertEquals("BLOCKED", service.preview(AUTH, "plant", graph, minute).scenario().status());
      sources.set(write(List.of(grant)));
      var preview = service.preview(AUTH, "plant", graph, minute);
      assertEquals("PRECHECKED", preview.scenario().status(), preview::toString);
      var saved = service.save(AUTH, "plant", graph, minute);
      assertEquals("COMMITTED", saved.phase());
      var revision = new Revision(saved.resultRevision());
      var reopened = service.revision(AUTH, "plant", graph, revision);
      assertEquals(preview.scenario().fingerprint(),
          string(read(rows.drafts.snapshot(ACTOR, graph, revision).analysisJson()), "powerPublicationFingerprint"));
      assertFalse(reopened.analysis().has("powerPublicationFingerprint"));
      assertFalse(reopened.analysis().has("powerTrialFingerprint"));
      assertFalse(service.get(AUTH, "plant", graph).analysis().has("powerPublicationFingerprint"));
      assertFalse(service.get(AUTH, "plant", graph).analysis().has("powerTrialFingerprint"));
      assertEquals(minute.graphJson(), reopened.graphJson());
      assertEquals(minute.editorStateJson(), reopened.editorStateJson());
      var digest = PackageDigest.ofBytes(rows.drafts.snapshot(ACTOR, graph, revision).graphJson().getBytes(UTF_8));
      var approval = new WindowPublication.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(), ACTOR.actorId(),
          graph, revision.value(), data.digest(), ref.contentDigest().value(), digest.value(), Long.MAX_VALUE);
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, false));
      if (http) {
        approvals.set(write(List.of(approval)).replace(digest.value(),
            PackageDigest.ofBytes(audit.graphJson().getBytes(UTF_8)).value()));
        assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, false));
      }
      approvals.set(write(List.of(approval)));
      var result = service.publication(AUTH, ACTOR, graph, revision, false);
      var plan = ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(result.graph().plan()));
      assertEquals(PowerPlan.RULE, plan.rules());
      assertEquals(http ? receiptTarget : null, PowerPlan.receipt(plan));
      var old = PowerPlan.power(digest, plan.nodes());
      if (http) {
        assertNotEquals(old.planFingerprint(), plan.planFingerprint());
        var wrong = new ExecutionPlan.HttpReceipt(receiptTarget.targetId(), new Revision("8"),
            receiptTarget.resourceDigest());
        assertNotEquals(PowerPlan.power(digest, plan.nodes(), wrong).planFingerprint(), plan.planFingerprint());
        var forged = new ExecutionPlan(plan.rules(), digest, plan.planningInputFingerprint(), old.planFingerprint(),
            plan.nodes(), plan.stages(), plan.exchanges(), plan.terminals());
        assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.freeze(forged));
      } else {
        assertEquals(old, plan);
        assertFalse(ExecutionPlanCodec.freeze(plan).payload().contains("HTTP_RECEIPT"));
      }
      var target = new OperatorPlanAdmission.Target(TrialPlan.CAPS, Set.of(new OperatorPlanAdmission.Format(
          io.gewu.platform.sdk.StateDescriptor.Kind.VALUE, new Identity("public-value-json"), new Revision("1"))),
          Set.of(new Identity("default")), Map.of(), Set.of(), true);
      PowerChannel.compile(plan, data.snapshot(), result.admission().receipts(), target,
          new SamplingAdmission.Capacity(1, 1, 1, 65536, 128, 2048, 64));
      // 从内部受保护的准入端点导出同一修订，后续 Worker 测试只读取响应正文和单独授权的快照。
      var providers = new DefaultListableBeanFactory();
      providers.registerSingleton("workbench", service);
      var credential = UUID.randomUUID().toString();
      var controller = new RunPreparationController(preparation, packages, new MockEnvironment()
          .withProperty("gewu.run-preparation.control-token", credential), providers.getBeanProvider(DebugSessions.class),
          providers.getBeanProvider(GraphWorkbenchService.class));
      var request = new MockHttpServletRequest();
      request.addHeader("Authorization", AUTH);
      request.setContent(write(Map.of("graphRevision", revision.value(),
          "planFingerprint", plan.planFingerprint().value())).getBytes(UTF_8));
      assertEquals(403, assertThrows(GraphException.class,
          () -> controller.sampling("plant", graph, "admission", request)).status());
      request.addHeader("X-Gewu-Run-Preparation-Authorization", "Bearer " + credential);
      var response = controller.sampling("plant", graph, "admission", request);
      assertEquals(200, response.getStatusCode().value());
      var body = response.getBody();
      assertEquals(plan, ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
          new PackageDigest(body.get("payloadDigest")), body.get("payload"))));
      assertEquals(result.resources(), decode(body.get("resources"), SamplingResources.class));
      assertEquals(result.admission().receipts().keySet(), decode(body.get("admission"), SamplingAdmission.class)
          .receipts().keySet());
      var prefix = http ? "target/power-http-" : "target/power-";
      Files.writeString(Path.of(prefix + "publication.json"), write(body));
      Files.writeString(Path.of(prefix + "snapshot.json"), new AssetBindingSnapshotJsonCodec().writeRoles(data.snapshot()));
      if (http) {
        outputs.set("[]");
        assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, true));
        outputs.set(allowed);
      }
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph,
          new Revision(created.resultRevision()), true));
      sources.set("[]");
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, true));
    }
  }
}
