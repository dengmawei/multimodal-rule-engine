package io.gewu.platform.workbench.graph.temperature;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.PointAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointAdmissionTest {
  private final String sdk = "sha256:" + "1".repeat(64);
  private final IdentityProof worker = new IdentityProof("worker", "session", sdk);
  private final String grant = "plant-a/worker/" + sdk;
  private final Set<String> capabilities = Set.of("KEYED_STATE_V1");
  private final List<String> members = List.of("P101", "P102");

  @Test void changesRequireNewPlanAndAreNeverSilentlyApplied() throws Exception {
    var draft = TemperaturePlan.fixed();
    var scope = PointAdmission.scope(draft.compile(), "plant-a");
    assertEquals(draft.snapshotRef(), scope.reference());
    assertEquals(members, scope.members());
    var changed = scope.compare(List.of("P101", "P102", "P103"), List.of("P103"), List.of("P103"));
    assertEquals("MEMBERS_CHANGED", changed.code());
    assertEquals(Set.of("input", "associate", "mean", "output"), Set.copyOf(changed.nodeIds()));
    assertEquals(List.of("P103"), changed.added());
    assertEquals(List.of("P102"), scope.compare(List.of("P101"), List.of(), List.of()).removed());
    assertEquals("BINDING_MISSING", scope.compare(members, List.of("P102"), List.of()).code());
    assertEquals("SNAPSHOT_MISMATCH", scope.compare(members, List.of(), List.of("P101")).code());
    assertNull(scope.compare(members, List.of(), List.of()));
    assertThrows(IllegalArgumentException.class, () -> PointAdmission.scope(draft.compile(), "other"));
  }

  @Test void unknownThroughputNeverOverridesCurrentAuthorityOrCapabilities() throws Exception {
    var scope = PointAdmission.scope(TemperaturePlan.fixed().compile(), "plant-a");
    var full = new Host(worker, capabilities, 0);
    assertEquals("PUBLISHABLE", scope.check(Phase.PUBLISH, full, grant).code());
    assertEquals("SCOPE_DENIED", scope.check(Phase.START, full, "").code());
    assertEquals("SDK_MISMATCH", scope.check(Phase.START, full, grant.replace('1','2')).code());
    var missing = scope.check(Phase.START, new Host(worker, Set.of(), 0), grant);
    assertEquals("CAPABILITY_MISSING", missing.code());
    assertEquals(List.of("associate"), missing.nodeIds());
    assertEquals("WAITING_CAPACITY", scope.check(Phase.START, full, grant).code());
    var ready = scope.check(Phase.START, new Host(worker, capabilities, 1), grant);
    assertEquals("STARTABLE", ready.code());
    assertTrue(ready.trafficWarning());
  }
}
