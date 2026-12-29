package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MeterDispatchTest {
  private final Scope scope = new Scope(new Identity("plant"), MeterPlan.RULE, new Identity("operation"));
  private final String digest = PackageDigest.ofBytes(new byte[]{1}).value();
  private final SamplingChannel.Storage storage = new SamplingChannel.Storage("plant", "operation",
      digest, "cluster", "raw", 0, 0, "journal", "topic-id", 40000, null, 15, 16777216);
  private final MeterChannel.Mark first = new MeterChannel.Mark("P1", "D1", 0, 2, 1000, "source-1", "proof-1");

  private final MeterChannel.Cutoff shift = new MeterChannel.Cutoff("shift", "P1", 2, 1000, 1100, "a", "s1");
  private final MeterChannel.Cutoff day = new MeterChannel.Cutoff("day", "P1", 2, 1000, 1100, "b", "d1");

  private MeterDispatch.Approval grant(String issuer, long expires) {
    return new MeterDispatch.Approval("plant", "operation", digest, digest, "raw-topic", 2,
        Map.of("D1", issuer), List.of(first), Map.of("shift", "a", "day", "b"), List.of(shift, day), expires);
  }

  @Test void onlyTheDeviceIssuerCanAttestToThisRun() {
    var valid = grant("source-1", Long.MAX_VALUE);
    var rows = new MeterDispatch.Approval[]{valid};
    assertEquals(valid, MeterDispatch.approved(rows, scope, storage));
    assertThrows(Refused.class, () -> grant("source-2", Long.MAX_VALUE));
    assertThrows(Refused.class, () -> MeterDispatch.approved(new MeterDispatch.Approval[]{}, scope, storage));
    assertThrows(Refused.class, () -> MeterDispatch.approved(
        new MeterDispatch.Approval[]{grant("source-1", 1)}, scope, storage));
    assertThrows(Refused.class, () -> MeterDispatch.approved(
        new MeterDispatch.Approval[]{valid, valid}, scope, storage));
    for (var other : List.of(new Scope(scope.space(), EventPlan.RULE, scope.run()),
        new Scope(scope.space(), scope.rules(), new Identity("other"))))
      assertThrows(Refused.class, () -> MeterDispatch.approved(rows, other, storage));
  }

  private MeterChannel.Start start(List<MeterChannel.Mark> marks, List<MeterChannel.Cutoff> cutoffs) {
    var host = new WorkerPreparation.IdentityProof("worker", "session", digest);
    var receipt = new WorkerPreparation.Receipt("cmd", "worker", "session", "operation", digest,
        WorkerPreparation.Receipt.OPERATORS_PREPARED);
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var stage : MeterPlan.IDS) {
      var partition = new Slot(new Identity(stage), new Identity("p0")).at(scope, new Identity("v1"));
      var head = new RuntimeCommit.Boundary(partition, 0, 0, new PackageDigest(digest));
      writers.add(new SamplingChannel.Writer(head, 1, new Identity("permit-" + stage),
          ManagedRunSample.codec, writers.size(), 0));
    }
    return new MeterChannel.Start(host, receipt, storage, writers, Long.MAX_VALUE, "topic-id", 3, marks, cutoffs);
  }

  @Test void cannotSkipEitherBranchOrReuseAnIssuerOrProof() {
    var marks = List.of(first);
    assertEquals(2, start(marks, List.of(shift, day)).cutoffs().size());
    for (var cuts : List.of(List.of(shift), List.of(day), List.of(shift, day, shift),
        List.of(shift, new MeterChannel.Cutoff("day", "P1", 2, 1000, 1100, "b", "s1")),
        List.of(shift, new MeterChannel.Cutoff("day", "P2", 2, 1000, 1100, "b", "d1")),
        List.of(shift, new MeterChannel.Cutoff("day", "P1", 4, 1000, 1100, "b", "d1"))))
      assertThrows(IllegalArgumentException.class, () -> start(marks, cuts));
    assertThrows(Refused.class, () -> new MeterDispatch.Approval("plant", "operation", digest, digest,
        "topic-id", 2, Map.of("D1", "source-1"), marks, Map.of("day", "a", "shift", "b"),
        List.of(shift, day), Long.MAX_VALUE));
  }

  @Test void anEmptyQueueDoesNotProveTimelySettlement() {
    var old = new MeterChannel.Queue("day", "P1", 0, null);
    assertNull(old.earliestTakeover());
    assertNull(old.latestTakeover());
    assertNull(old.lastSealed());
    assertThrows(IllegalArgumentException.class, () -> new MeterChannel.Queue("day", "P1", 1, null));
    assertThrows(IllegalArgumentException.class,
        () -> new MeterChannel.Queue("shift", "P1", 1, 2L, 3L, 4L, 5L));
    assertThrows(IllegalArgumentException.class,
        () -> new MeterChannel.Queue("day", "P1", 0, null, null, 4L, 5L));
  }
}
