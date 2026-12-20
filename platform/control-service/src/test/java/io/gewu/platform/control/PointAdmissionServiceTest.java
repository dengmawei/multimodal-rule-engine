package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.AssetManagement.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.api.RunStartController;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.plan.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class PointAdmissionServiceTest {
  private final String space = "plant-a";
  private final String token = "Bearer " + "T".repeat(40);
  private final String sdk = "sha256:" + "a".repeat(64);
  private final Actor actor = new Actor("tenant", "org", space, "editor", "control", Long.MAX_VALUE);
  private final Access access = new Access(new Identity(space), false, Long.MAX_VALUE);
  private final AssetManagement assets = mock(AssetManagement.class);
  private final RunPreparationAuthority authority = mock(RunPreparationAuthority.class);
  private final WorkerPreparationAuthority worker = mock(WorkerPreparationAuthority.class);
  private final RunStartStore store = mock(RunStartStore.class);
  private String grant = "plant-a/worker/" + sdk;
  private final PointAdmissionService points = new PointAdmissionService((bearer, id) -> access, assets, space, () -> grant);
  private final RunStartCoordinator coordinator = new RunStartCoordinator(store, authority, null, worker,
      null, SampleResultPolicy.parse(""), false, false, false, null, points);

  @Test void rechecksFrozenPlanAndStopsBeforeFixingOrAcquiringReferences() throws Exception {
    var encoded = new ExecutionPlanCodec.Frozen(
        new PackageDigest("sha256:5629ef85e96bddff048d20dce4208ec5baf07e6842173943408f942fa1d199bd"),
        Files.readString(Path.of("../docs/point-admission/frozen.json")));
    var plan = ExecutionPlanCodec.read(encoded);
    var ref = PointAdmission.scope(plan, space).reference();
    var command = new Command("admission", "g", "g", "1", plan.planFingerprint().value());
    var identity = new WorkerPreparation.IdentityProof("worker", "session", sdk);
    when(authority.authorize(token, space)).thenReturn(actor);
    when(authority.plan(token, actor, command)).thenReturn(encoded);
    var initial = new Comparison(null, new Difference(List.of("P101", "P102"), List.of(), List.of(), List.of(), List.of()));
    var added = List.of("P103");
    var changed = new Comparison(null, new Difference(List.of("P101", "P102", "P103"), added, List.of(), added, added));
    when(assets.compareCurrent(access, ref)).thenReturn(initial, changed, initial);
    when(worker.pointHost()).thenReturn(new PointAdmission.Host(identity, Set.of("KEYED_STATE_V1"), 0),
        new PointAdmission.Host(identity, Set.of(), 0));

    var controller = new RunStartController(coordinator, null);
    var request = new MockHttpServletRequest();
    request.addHeader("Authorization", token);
    request.setContent(ControlJson.write(Map.of("graphId", "g", "graphRevision", "1",
        "planFingerprint", command.planFingerprint())).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var response = controller.admission(space, "PUBLISH", request);
    assertEquals("PUBLISHABLE", ((PointAdmission.Decision) ((Map<?, ?>) response.getBody()).get("decision")).code());
    var drift = coordinator.admission(token, space, command, PointAdmission.Phase.START);
    assertEquals("MEMBERS_CHANGED", drift.code());
    assertEquals(added, drift.added());
    verifyNoInteractions(store);

    var row = mock(Row.class);
    when(row.phase()).thenReturn(Phase.ACCEPTED);
    when(row.command()).thenReturn(command);
    when(store.find(actor, "admission")).thenReturn(row);
    assertEquals("CAPABILITY_MISSING", assertThrows(RunStartException.class,
        () -> coordinator.prepare(token, space, "admission")).code());
    grant = "";
    assertEquals("SCOPE_DENIED", assertThrows(RunStartException.class,
        () -> coordinator.prepare(token, space, "admission")).code());
    verify(store, never()).fix(any(), any(), any());
    verify(authority, never()).acquire(any(), any(), any());
  }
}
