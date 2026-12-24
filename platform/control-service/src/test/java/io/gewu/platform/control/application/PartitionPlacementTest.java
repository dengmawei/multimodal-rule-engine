package io.gewu.platform.control.application;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.application.PartitionPlacement.Worker;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PointAdmission.Host;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PartitionPlacementTest {
  private final Identity id = new Identity("pump");
  private final PackageDigest sdk = PackageDigest.ofBytes(new byte[0]);
  private final Boundary start = new Boundary(new Partition(id, id, id, id, id), 0, 0, sdk);
  private final List<Entry> entries = new ArrayList<>();
  private final Set<String> required = Set.of("KEYED_STATE_V1");
  private final IdentityProof a = new IdentityProof("a", "session-a", sdk.value());
  private final IdentityProof b = new IdentityProof("b", "session-b", sdk.value());
  private Host first = new Host(a, required, 1);
  private Host second = new Host(b, required, 2);
  private long now;
  private boolean allowed = true;
  private final Access access = new Access() {
    public boolean canRead(Identity worker, Partition partition) { return true; }
    public boolean canWrite(Identity worker, Permit permit) { return allowed; }
    public Input accepted(Boundary before) { throw new AssertionError(); }
  };

  private PartitionCoordinator open() {
    return new PartitionCoordinator(start, access, new Journal() {
      public void recover(Consumer<Entry> reader) { entries.forEach(reader); }
      public void append(Entry entry, Runnable check) { check.run(); entries.add(entry); }
      public void close() {}
    });
  }

  private PartitionPlacement schedule(PartitionCoordinator log) {
    return new PartitionPlacement(log, List.of(new Worker(a, () -> first), new Worker(b, () -> {
      if (second == null) throw new RunStartException("WORKER_PREPARATION_RESULT_UNKNOWN", 503);
      return second;
    })), sdk, required, Duration.ofNanos(10), () -> now);
  }

  @Test void prefersCapacityAndKeepsBusyOwnerAcrossReplay() {
    var decision = schedule(open()).reconcile().orElseThrow();
    assertEquals(b, decision.target());
    second = new Host(b, required, 0);
    assertEquals(decision, schedule(open()).reconcile().orElseThrow());
    assertEquals(1, entries.size());
  }

  @Test void noEligibleSessionDoesNotCreateGrant() {
    var log = open();
    var scheduler = schedule(log);
    first = new Host(a, Set.of(), 1);
    second = new Host(b, required, 0);
    assertTrue(scheduler.reconcile().isEmpty());
    first = new Host(new IdentityProof("a", "other", sdk.value()), required, 1);
    second = new Host(a, required, 2);
    assertTrue(scheduler.reconcile().isEmpty());
    var wrong = new IdentityProof("c", "session-c", PackageDigest.ofBytes(new byte[]{1}).value());
    var invalid = new PartitionPlacement(log, List.of(new Worker(wrong, () -> new Host(wrong, required, 1))),
        sdk, required, Duration.ofSeconds(1), () -> now);
    assertTrue(invalid.reconcile().isEmpty());
    assertTrue(entries.isEmpty());
  }

  @Test void returningSessionResetsGraceAndLossTransfersOnlyOnce() {
    var scheduler = schedule(open());
    var initial = scheduler.reconcile().orElseThrow();
    second = null;
    assertTrue(scheduler.reconcile().isEmpty());
    now = 9;
    second = new Host(b, required, 1);
    assertEquals(initial, scheduler.reconcile().orElseThrow());
    second = null;
    assertTrue(scheduler.reconcile().isEmpty());
    now = 18;
    assertTrue(scheduler.reconcile().isEmpty());
    now = 19;
    var next = scheduler.reconcile().orElseThrow();
    assertEquals(a, next.target());
    assertEquals(2, next.grant().permit().ownerEpoch());
    second = new Host(b, required, 10);
    assertEquals(next, scheduler.reconcile().orElseThrow());
    assertEquals(2, entries.size());
  }

  @Test void staleProbeCannotReplaceConcurrentGrant() {
    var log = open();
    var scheduler = new PartitionPlacement(log, List.of(new Worker(a, () -> {
      log.assign(0, start, PartitionPlacement.session(b));
      return first;
    })), sdk, required, Duration.ofSeconds(1), () -> now);
    assertEquals("PARTITION_ASSIGNMENT_CHANGED", assertThrows(IllegalStateException.class,
        scheduler::reconcile).getMessage());
    assertEquals(1, entries.size());
  }

  @Test void revokedAuthorityBlocksExistingAndNewHolders() {
    var scheduler = schedule(open());
    allowed = false;
    assertThrows(SecurityException.class, scheduler::reconcile);
    allowed = true;
    assertEquals(b, scheduler.reconcile().orElseThrow().target());
    allowed = false;
    assertThrows(SecurityException.class, scheduler::reconcile);
    assertEquals(1, entries.size());
  }
}
