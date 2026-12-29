package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.PointRule;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.SamplingGate;
import io.gewu.platform.control.domain.TransferChecks;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.Control;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.client.ControlJson.write;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditParentObservationTest extends ManagedRunSample {
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final SamplingRuntimeSessions sessions = mock(SamplingRuntimeSessions.class);
  private final Viewer viewer = new Viewer("tenant", "org", "plant", "operator", "service", Long.MAX_VALUE);
  private final ManagedRunHost.Policy[] grants = {new ManagedRunHost.Policy(
      "tenant", "org", "plant", "service", "operator", "pump", "run1", Long.MAX_VALUE, Set.of(Operation.START))};
  private final ManagedSamplingObservations projection = new ManagedSamplingObservations(
      new ManagedRunHost(() -> grants, Clock.systemUTC()), mapper, () -> sessions);
  private final State control;

  AuditParentObservationTest() throws Exception {
    var command = cmd("start", 0, Operation.START, "v1", 1);
    var proof = evidence(command, State.empty());
    var prepared = new TransferChecks.Prepared(Plan.freeze(scope, command.version(), proof.compiled(), sdk, codec,
        proof.calendars()), proof.reservation(), proof.cuts(), proof.restored(), proof.restoreBytes());
    control = TransferChecks.decide(actor, State.empty(), command, prepared).state();
  }

  private SamplingLifecycle.Head head(String space, String version, long until) {
    var owner = new PointRule.Scope("tenant", "org", space, "service");
    var original = new PointRule.Material("run1", "operator", "graph", "3", "original", null, null, null, version);
    var latest = new PointRule.Material("run2", "operator", "graph", "4", "new", null, null, null, "v2");
    var state = new PointRule.State(owner, "graph", 2, latest, original, PointRule.Status.RUNNING, null,
        1, first.workerId(), first.sessionId());
    var gate = mock(SamplingGate.class);
    when(gate.validUntilMillis()).thenReturn(until);
    return new SamplingLifecycle.Head(state, gate);
  }

  private Map<String, Object> read(SamplingLifecycle.Head head, boolean audit) {
    var row = new LinkedHashMap<String, Object>();
    row.put("operationId", "run1");
    row.put("runScope", "run1");
    row.put("version", head.state().run().version());
    row.put("actions", List.of(PointRule.Action.STOP));
    row.put("cause", "WAITING_INPUT");
    var batch = projection.batch(viewer);
    batch.include(scope.rules(), row, "3", "original");
    if (audit) batch.audit(scope.rules(), head, row);
    var rows = new ArrayList<Map<String,Object>>(List.of(row));
    batch.apply(rows);
    return rows.get(0);
  }

  @Test void onlyCurrentAuthorizedAuditExposesFrozenRun() {
    var head = head("plant", "v1", Long.MAX_VALUE);
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("plant", "pump", "run1", write(control))));
    when(sessions.auditCurrent(scope, head, control)).thenReturn(true);
    var row = read(head, true);
    assertEquals("3", row.get("graphRevision"));
    assertEquals("original", row.get("planFingerprint"));
    assertEquals("WAITING_INPUT", row.get("cause"));
    assertFalse(read(head, false).containsKey("graphRevision"));
    assertFalse(read(head("plant", "v2", Long.MAX_VALUE), true).containsKey("planFingerprint"));
    assertFalse(read(head("other", "v1", Long.MAX_VALUE), true).containsKey("graphRevision"));
    assertFalse(read(head("plant", "v1", 1), true).containsKey("planFingerprint"));
    org.mockito.Mockito.verify(sessions, times(1)).auditCurrent(any(), any(), any());

    when(sessions.auditCurrent(scope, head, control)).thenReturn(false);
    assertFalse(read(head, true).containsKey("graphRevision"));
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("plant", "pump", "different", write(control))));
    assertFalse(read(head, true).containsKey("planFingerprint"));
  }

  @Test void losingVisibilityDuringReadCannotExposeLocation() {
    var head = head("plant", "v1", Long.MAX_VALUE);
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("plant", "pump", "run1", write(control))));
    when(sessions.auditCurrent(scope, head, control)).thenAnswer(call -> {
      grants[0] = new ManagedRunHost.Policy("tenant", "org", "plant", "service", "operator", "pump",
          "run1", 1, Set.of(Operation.START));
      return true;
    });
    var row = read(head, true);
    assertFalse(row.containsKey("graphRevision"));
    assertFalse(row.containsKey("planFingerprint"));
  }
}
