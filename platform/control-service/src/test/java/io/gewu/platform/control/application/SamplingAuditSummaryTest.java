package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.SamplingGate;
import io.gewu.platform.control.persistence.SamplingRuleMapper;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 审计型计划仍须登记受管关联键，且不应向普通采样会话索取诊断帧。 */
class SamplingAuditSummaryTest {
  @ParameterizedTest
  @ValueSource(strings = {"managed-window-timely-v1", "managed-group-alarm-v1", "managed-meter-reports-v1"})
  void includesFrozenRunBeforeSkippingDiagnostics(String rule) {
    var db = mock(SamplingRuleMapper.class);
    var protection = mock(SamplingProtection.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var batch = mock(ManagedSamplingObservations.Batch.class);
    var service = new SamplingLifecycle(db, null, protection, worker, "plant");
    var viewer = new PointRunObservations.Scope("tenant", "org", "plant", "service");
    var actor = new Actor("tenant", "org", "plant", "operator", "service", Long.MAX_VALUE);
    when(protection.authorize("user", "plant")).thenReturn(actor);
    when(db.runs("plant")).thenReturn(List.of("head"));

    var run = mock(Material.class);
    var frozen = mock(ExecutionPlanCodec.Frozen.class);
    when(run.frozen()).thenReturn(frozen);
    when(run.owner()).thenReturn("operation");
    when(run.version()).thenReturn("v1");
    when(run.revision()).thenReturn("1");
    when(run.fingerprint()).thenReturn("original");
    when(run.snapshotBody()).thenReturn("snapshot");
    var published = mock(Material.class);
    when(published.version()).thenReturn("v2");
    var state = new State(Scope.of(actor), "graph", 2, published, run, Status.RUNNING, null, 1, "host", "session");
    var gate = mock(SamplingGate.class);
    when(gate.validUntilMillis()).thenReturn(Long.MAX_VALUE);
    var head = new SamplingLifecycle.Head(state, gate);
    var evidence = mock(SamplingProtection.Evidence.class, RETURNS_DEEP_STUBS);
    when(evidence.snapshots().get(0).groupId()).thenReturn(new Identity("group"));
    var plan = mock(ExecutionPlan.class);
    when(plan.rules()).thenReturn(new Identity(rule));

    try (var json = mockStatic(ControlJson.class); var codec = mockStatic(ExecutionPlanCodec.class)) {
      json.when(() -> ControlJson.read(any(), eq(SamplingLifecycle.Head.class))).thenReturn(head);
      json.when(() -> ControlJson.read(any(), eq(SamplingProtection.Evidence.class))).thenReturn(evidence);
      codec.when(() -> ExecutionPlanCodec.read(frozen)).thenReturn(plan);

      var rows = service.observations("user", viewer, false, batch);
      assertEquals(1, rows.size());
      var row = rows.get(0);
      assertEquals("v1", row.get("version"));
      assertEquals("v2", row.get("latestVersion"));
      assertEquals("WAITING_INPUT", row.get("cause"));
      assertEquals(List.of(Action.PAUSE, Action.STOP), row.get("actions"));
      var order = inOrder(batch);
      order.verify(batch).include(new Identity(rule), row, "1", "original");
      order.verify(batch).apply(rows);
      codec.verify(() -> ExecutionPlanCodec.read(frozen), times(1));
      verifyNoInteractions(worker);
      verify(published, never()).frozen();
    }
  }
}
