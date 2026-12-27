package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AlarmDispatchTest {
  private final Scope scope = new Scope(new Identity("plant"), AlarmPlan.RULE, new Identity("operation"));
  private final String digest = PackageDigest.ofBytes(new byte[]{1}).value();
  private final SamplingChannel.Storage storage = new SamplingChannel.Storage("plant", "operation",
      digest, "cluster", "raw", 0, 0, "journal", "topic-id", 40000, null, 15, 16777216);
  private final AlarmChannel.Mark first = new AlarmChannel.Mark("P1", "D1", 0, 2, 1000, "source-1", "proof-1");

  private AlarmDispatch.Approval grant(String issuer, long expires) {
    return new AlarmDispatch.Approval("plant", "operation", digest, digest, "raw-topic", 2,
        Map.of("D1", issuer), List.of(first), expires);
  }

  @Test void onlyTheDeviceIssuerCanAttestToThisRun() {
    var valid = grant("source-1", Long.MAX_VALUE);
    var rows = new AlarmDispatch.Approval[]{valid};
    assertEquals(valid, AlarmDispatch.approved(rows, scope, storage));
    assertThrows(Refused.class, () -> grant("source-2", Long.MAX_VALUE));
    assertThrows(Refused.class, () -> AlarmDispatch.approved(new AlarmDispatch.Approval[]{}, scope, storage));
    assertThrows(Refused.class, () -> AlarmDispatch.approved(
        new AlarmDispatch.Approval[]{grant("source-1", 1)}, scope, storage));
    assertThrows(Refused.class, () -> AlarmDispatch.approved(
        new AlarmDispatch.Approval[]{valid, valid}, scope, storage));
    for (var other : List.of(new Scope(scope.space(), EventPlan.RULE, scope.run()),
        new Scope(scope.space(), scope.rules(), new Identity("other"))))
      assertThrows(Refused.class, () -> AlarmDispatch.approved(rows, other, storage));
  }

  private AlarmChannel.Start start(List<AlarmChannel.Mark> marks) {
    var host = new WorkerPreparation.IdentityProof("worker", "session", digest);
    var receipt = new WorkerPreparation.Receipt("cmd", "worker", "session", "operation", digest,
        WorkerPreparation.Receipt.OPERATORS_PREPARED);
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var stage : AlarmPlan.IDS) {
      var partition = new Slot(new Identity(stage), new Identity("p0")).at(scope, new Identity("v1"));
      var head = new RuntimeCommit.Boundary(partition, 0, 0, new PackageDigest(digest));
      writers.add(new SamplingChannel.Writer(head, 1, new Identity("permit-" + stage),
          ManagedRunSample.codec, writers.size(), 0));
    }
    return new AlarmChannel.Start(host, receipt, storage, writers, Long.MAX_VALUE, "topic-id", 3, marks);
  }

  @Test void rejectsEmptyDuplicateReorderedAndUnobservedPrefixes() {
    assertThrows(IllegalArgumentException.class, () -> start(List.of()));
    var other = new AlarmChannel.Mark("P2", "D2", 0, 2, 1000, "source-2", "proof-2");
    assertEquals(2, start(List.of(first, other)).marks().size());
    for (var bad : List.of(first,
        new AlarmChannel.Mark("P2", "D2", 0, 2, 1000, "source-2", "proof-1"),
        new AlarmChannel.Mark("P1", "D1", 0, 3, 900, "source-1", "proof-3"),
        new AlarmChannel.Mark("P1", "D1", 1, 3, 1100, "source-1", "proof-3"),
        new AlarmChannel.Mark("P1", "D1", 0, 1, 1100, "source-1", "proof-3"),
        new AlarmChannel.Mark("P1", "D1", 0, 4, 1100, "source-1", "proof-3")))
      assertThrows(IllegalArgumentException.class, () -> start(List.of(first, bad)));
  }
}
