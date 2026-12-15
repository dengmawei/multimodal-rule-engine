package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.control.domain.UnitMigration;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StageReplicaDriverTest {
  private final RunStartStore store = mock(RunStartStore.class);
  private final WorkerPreparationAuthority target = mock(WorkerPreparationAuthority.class);
  private final StageReplicaDriver driver = new StageReplicaDriver(store, Map.of("worker-b", target));
  private final Actor actor = mock(Actor.class);
  private final Row row = mock(Row.class);
  private final Identity stage = new Identity("stage");
  private final String digest = PackageDigest.ofBytes(new byte[]{1}).value();
  private final WorkerPreparation.IdentityProof session = new WorkerPreparation.IdentityProof("worker-b", "session-b", digest);

  @Test
  void retriesTheDurableCommandOnTheOriginalSessionWithoutLookingUpANewIdentity() {
    var preparing = replica(StageReplica.State.PREPARING);
    var ready = replica(StageReplica.State.READY);
    var wire = mock(WorkerPreparation.Command.class);
    var receipt = mock(WorkerPreparation.Receipt.class);
    var proof = mock(InitialUnitPreparation.Ready.class);
    when(store.readStageReplica(actor, row, "placement")).thenReturn(preparing);
    when(store.references(actor, row)).thenReturn(List.of());
    when(row.stageWorkerCommand(preparing.commandId(), session, stage, List.of())).thenReturn(wire);
    when(wire.digest()).thenReturn(preparing.commandDigest());
    when(target.query(wire)).thenReturn(receipt);
    when(receipt.state()).thenReturn(WorkerPreparation.Receipt.OPERATORS_PREPARED);
    when(target.prepareUnits(wire)).thenReturn(proof);
    when(store.recordStageReplicaReady(actor, row, "placement", proof)).thenReturn(ready);

    assertEquals(ready, driver.prepare(actor, row, "placement", stage, "worker-b"));
    verify(target, never()).identity();
    verify(target, never()).prepare(any());
  }

  @Test
  void rejectsSameRequestChangedToAnotherTargetBeforeSendingACommand() {
    when(store.readStageReplica(actor, row, "placement")).thenReturn(replica(StageReplica.State.PREPARING));
    assertEquals("STAGE_REPLICA_REQUEST_CONFLICT", assertThrows(RunStartException.class,
        () -> driver.prepare(actor, row, "placement", stage, "worker-c")).code());
    verify(target, never()).identity();
    verify(target, never()).query(any());
  }

  @Test
  void sharedRunResourcesRemainHeldUntilTheRemoteReplicaCloseIsProven() {
    var preparing = replica(StageReplica.State.PREPARING);
    var draining = replica(StageReplica.State.DRAINING);
    var closed = replica(StageReplica.State.CLOSED);
    var wire = mock(WorkerPreparation.Command.class);
    var proof = mock(WorkerPreparation.Receipt.class);
    when(store.openStageReplicas(actor, row, 1)).thenReturn(List.of(preparing), List.of());
    when(store.beginStageReplicaDrain(actor, row, "placement")).thenReturn(draining);
    when(store.references(actor, row)).thenReturn(List.of());
    when(row.stageWorkerCommand(draining.commandId(), session, stage, List.of())).thenReturn(wire);
    when(wire.digest()).thenReturn(draining.commandDigest());
    when(target.close(wire)).thenThrow(new RunStartException("WORKER_RESULT_UNKNOWN", 503)).thenReturn(proof);
    when(store.recordStageReplicaClosed(actor, row, "placement", proof)).thenReturn(closed);

    assertThrows(RunStartException.class, () -> driver.closeBatch(actor, row, 1));
    verify(store, never()).recordStageReplicaClosed(any(), any(), any(), any());
    when(store.openStageReplicas(actor, row, 1)).thenReturn(List.of(draining), List.of());
    assertEquals(true, driver.closeBatch(actor, row, 1));
    verify(store).recordStageReplicaClosed(actor, row, "placement", proof);
  }

  @Test
  void changedTargetSessionDoesNotFreezeTheOriginalOwner() {
    var preparing = migration(UnitMigration.State.PRECOPY);
    when(store.readUnitMigration(actor, row, "move")).thenReturn(preparing);
    when(store.unitMigrationTarget(actor, row, "move")).thenReturn(replica(StageReplica.State.READY));
    when(target.identity()).thenReturn(new WorkerPreparation.IdentityProof("worker-b", "replacement-session", digest));

    assertEquals("UNIT_MIGRATION_TARGET_SESSION_CHANGED",
        assertThrows(RunStartException.class, () -> driver.cutoverUnit(actor, row, "move")).code());
    verify(store, never()).freezeUnitMigration(actor, row, "move");
  }

  @Test
  void cutoverKeepsDurableBoundariesAndRepeatedRequestsReadTerminalState() {
    var preparing = migration(UnitMigration.State.PRECOPY);
    var frozen = migration(UnitMigration.State.FROZEN);
    var switched = migration(UnitMigration.State.SWITCHED);
    when(store.readUnitMigration(actor, row, "move")).thenReturn(preparing, switched);
    when(store.unitMigrationTarget(actor, row, "move")).thenReturn(replica(StageReplica.State.READY));
    when(target.identity()).thenReturn(session);
    when(store.freezeUnitMigration(actor, row, "move")).thenReturn(frozen);
    when(store.nextUnitMigrationCopy(actor, row, "move")).thenReturn(new UnitMigration.Step(frozen, null));
    when(store.switchUnitMigration(actor, row, "move")).thenReturn(switched);

    assertEquals(switched, driver.cutoverUnit(actor, row, "move"));
    assertEquals(switched, driver.cutoverUnit(actor, row, "move"));
    var order = inOrder(store, target);
    order.verify(target).identity();
    order.verify(store).freezeUnitMigration(actor, row, "move");
    order.verify(store).nextUnitMigrationCopy(actor, row, "move");
    order.verify(store).switchUnitMigration(actor, row, "move");
    verify(target).identity();
  }

  private UnitMigration migration(UnitMigration.State state) {
    return new UnitMigration("operation", "move", stage.value(), "unit", "placement", 1, "branch", "source-session",
        state, null, null, null, null);
  }

  private StageReplica replica(StageReplica.State state) {
    return new StageReplica("operation", "placement", stage.value(), "replica", session.workerId(),
        session.sessionId(), session.sdkDigest(), "prepare-command", digest, digest, state);
  }
}
