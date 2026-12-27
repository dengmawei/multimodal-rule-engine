package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EventDispatchTest {
  private final Scope scope = new Scope(new Identity("plant"), new Identity("managed-window-timely-v1"),
      new Identity("operation"));
  private final String fingerprint = PackageDigest.ofBytes(new byte[] {1}).value();
  private final SamplingChannel.Storage storage = new SamplingChannel.Storage("plant", "operation",
      fingerprint, "cluster", "raw", 0, 0, "journal", "topic-id", 15000, null, 4, 16777216);
  private final EventChannel.Mark mark = new EventChannel.Mark("P1", 3, 10000, 11000, "prefix");

  private EventDispatch.Approval grant(String space, String operation, String plan, long expires) {
    return new EventDispatch.Approval(space, operation, plan, "raw-topic", 4, List.of(mark), expires);
  }

  @Test void onlyOneLiveApprovalForTheExactRunAndPlan() {
    var valid = grant("plant", "operation", fingerprint, Long.MAX_VALUE);
    assertEquals(valid, EventDispatch.approved(new EventDispatch.Approval[]{valid}, scope, storage));
    for (var mismatch : List.of(grant("other", "operation", fingerprint, Long.MAX_VALUE),
        grant("plant", "another", fingerprint, Long.MAX_VALUE),
        grant("plant", "operation", PackageDigest.ofBytes(new byte[] {2}).value(), Long.MAX_VALUE),
        grant("plant", "operation", fingerprint, 1L)))
      assertThrows(Refused.class, () -> EventDispatch.approved(new EventDispatch.Approval[]{mismatch}, scope, storage));
    assertThrows(Refused.class, () -> EventDispatch.approved(new EventDispatch.Approval[]{}, scope, storage));
    assertThrows(Refused.class, () -> EventDispatch.approved(new EventDispatch.Approval[]{valid, valid}, scope, storage));
  }

  @Test void noCutoffAheadOfTimeOrBeyondTheReceivedPrefix() {
    assertThrows(IllegalArgumentException.class, () -> new EventChannel.Mark("P1", 3, 10000, 9999, "early"));
    var host = new WorkerPreparation.IdentityProof("worker", "session", fingerprint);
    var receipt = new WorkerPreparation.Receipt("cmd", "worker", "session", "operation", fingerprint,
        WorkerPreparation.Receipt.OPERATORS_PREPARED);
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var stage : List.of("source", "window", "equal")) {
      var partition = new Slot(new Identity(stage), new Identity("p0")).at(scope, new Identity("v1"));
      var head = new RuntimeCommit.Boundary(partition, 0, 0, new PackageDigest(fingerprint));
      writers.add(new SamplingChannel.Writer(head, 1, new Identity("permit-" + stage),
          ManagedRunSample.codec, writers.size(), 0));
    }
    for (var second : List.of(new EventChannel.Mark("P2", 5, 10000, 11000, "outside"),
        new EventChannel.Mark("P2", 2, 10000, 11000, "backwards"),
        new EventChannel.Mark("P2", 3, 10000, 11000, "prefix"),
        new EventChannel.Mark("P1", 3, 10000, 11000, "same-member"),
        new EventChannel.Mark("P2", 3, 10000, 12000, "expired")))
      assertThrows(IllegalArgumentException.class, () -> new EventChannel.Start(host, receipt, storage, writers,
          12000, "raw-topic", 4, List.of(mark, second)));
    var second = new EventChannel.Mark("P2", 3, 10000, 11000, "second");
    var start = new EventChannel.Start(host, receipt, storage, writers, 12000, "raw-topic", 4, List.of(mark, second));
    assertEquals(start.digest(), WorkerPreparationCodec.read(WorkerPreparationCodec.write(start)
        .getBytes(java.nio.charset.StandardCharsets.UTF_8), EventChannel.Start.class).digest());
  }
}
