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

  private static final class Host implements GraphPointBindings.Reader {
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

  @Test void publishesOnlyTheAuthorizedMinuteRevision() throws Exception {
    try (var packages = new WindowTrialPackages(root, false, Path.of("../operator-examples/power-integral/target/packages"))) {
      var rows = new WindowTrialRows();
      var host = new Host();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var sources = new AtomicReference<>("[]");
      var approvals = new AtomicReference<>("[]");
      var directory = new WindowSourceDirectory(authority, () -> "[]", () -> "[]", () -> "[]", sources::get);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(host), null, host::grants, Optional.of(directory), null,
          new WindowPublication(() -> "[]", () -> "[]", () -> "[]", approvals::get, preparation));
      var created = service.create(AUTH, "plant", "new-power", "空白");
      var graph = created.graphId();
      var data = host.data = ScenarioPlanningTest.powerInput(packages.digests(), created.resultRevision());
      var ref = data.snapshot().ref();
      var source = new WindowSourceDirectory.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(), ACTOR.actorId(),
          "U01", "1", data.digest(), ref.revision().value(), ref.contentDigest().value(),
          packages.digests().get("gewu.industrial.power-reading"), 1, ref.contentDigest().value(), Long.MAX_VALUE);
      var grant = new WindowSourceDirectory.PowerGrant(source, PowerSource.Evidence.MEASURED_GOOD,
          15000, packages.digests().get("gewu.industrial.power-integral"), 1);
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
      var minute = input("save", created.resultRevision(), edit.title(), write(tree), edit.editorStateJson());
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
      var digest = PackageDigest.ofBytes(rows.drafts.snapshot(ACTOR, graph, revision).graphJson().getBytes(UTF_8));
      var approval = new WindowPublication.Grant(ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(), ACTOR.actorId(),
          graph, revision.value(), data.digest(), ref.contentDigest().value(), digest.value(), Long.MAX_VALUE);
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, false));
      approvals.set(write(List.of(approval)));
      var result = service.publication(AUTH, ACTOR, graph, revision, false);
      var plan = ExecutionPlanCodec.read(ExecutionPlanCodec.freeze(result.graph().plan()));
      assertEquals(PowerPlan.RULE, plan.rules());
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
      Files.writeString(Path.of("target/power-publication.json"), write(body));
      Files.writeString(Path.of("target/power-snapshot.json"), new AssetBindingSnapshotJsonCodec().writeRoles(data.snapshot()));
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph,
          new Revision(created.resultRevision()), true));
      sources.set("[]");
      assertThrows(GraphException.class, () -> service.publication(AUTH, ACTOR, graph, revision, true));
    }
  }
}
