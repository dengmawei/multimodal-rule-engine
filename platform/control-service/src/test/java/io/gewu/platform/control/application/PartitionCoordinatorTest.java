package io.gewu.platform.control.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PartitionCoordinatorTest {
  private final Identity a = new Identity("a");
  private final Identity b = new Identity("b");
  private final Partition partition = new Partition(a, b, a, b, a);
  private final byte[] bytes = "original".getBytes(UTF_8);
  private final String encoded = PartitionUpdate.encode(bytes);
  private final Boundary start = new Boundary(partition, 0, 20, PackageDigest.ofBytes(bytes));
  private final Input input = new Input(20, 21, new ResultDelivery.Trigger(a, 0, 700, b, a),
      PackageDigest.ofBytes(bytes));
  private final PartitionUpdate update = new PartitionUpdate(input, encoded, encoded, List.of());
  private final List<Entry> history = new ArrayList<>();
  private boolean allowed = true;
  private Runnable afterSend = () -> {};
  private final Journal journal = new Journal() {
    public void recover(Consumer<Entry> reader) { history.forEach(reader); }
    public void append(Entry entry, Runnable check) {
      afterSend.run();
      check.run();
      history.add(entry);
    }
    public void close() {}
  };
  private final Access access = new Access() {
    public boolean canRead(Identity worker, Partition key) { return partition.equals(key); }
    public boolean canWrite(Identity worker, Permit permit) { return allowed; }
    public Input accepted(Boundary head) { return input; }
  };
  private final PartitionCoordinator control = new PartitionCoordinator(start, access, journal);
  private final Permit permit = control.assign(0, start, a).permit();
  private final Candidate first = update.prepare(permit, start);

  @Test void revokeDuringTransactionStopsWritesAndRequiresRecovery() {
    afterSend = () -> allowed = false;
    assertThrows(SecurityException.class, () -> control.submit(a, first));
    assertEquals(1, history.size());
    assertEquals(Outcome.UNKNOWN, control.lookup(a, first.frame()).outcome());
    assertThrows(IllegalStateException.class, () -> control.assign(1, start, b));
    assertThrows(IllegalStateException.class, () -> control.committed(1));

    var recovered = new PartitionCoordinator(start, access, journal);
    assertThrows(SecurityException.class, () -> recovered.submit(a, first));
    assertEquals(start, recovered.head());
  }

  @Test void verifyAcceptedRangePermitAndFullPredecessorBeforeWriting() {
    var fork = new Boundary(partition, 0, 20, PackageDigest.ofBytes(new byte[0]));
    var other = new Permit(partition, permit.ownerEpoch(), b);
    var skip = new Input(20, 22, input.trigger(), input.inputDigest());
    var wrong = new PartitionUpdate(skip, encoded, encoded, List.of());
    for (var candidate : List.of(update.prepare(permit, fork), update.prepare(other, start), wrong.prepare(permit, start))) {
      assertThrows(IllegalStateException.class, () -> control.submit(a, candidate));
    }
    assertThrows(SecurityException.class, () -> control.lookup(b, first.frame()));
    assertEquals(1, history.size());
    assertEquals(control.submit(a, first), control.submit(a, first));
    assertEquals(2, history.size());
    assertThrows(IllegalStateException.class, () -> control.assign(1, start, b));

    control.assign(1, control.head(), b);
    assertEquals(Outcome.COMMITTED, control.lookup(a, first.frame()).outcome());
    assertThrows(IllegalStateException.class, () -> control.submit(a, first));
    assertEquals(3, history.size());
  }

  @Test void materialCorruptionOrMissingGrantPreventsRecovery() {
    var changed = PartitionUpdate.encode("changed".getBytes(UTF_8));
    assertThrows(IllegalArgumentException.class, () -> new PartitionUpdate(input, changed, encoded, List.of()));
    var altered = new PartitionUpdate(input, encoded, changed, List.of());
    assertThrows(IllegalArgumentException.class, () -> new Candidate(first.frame(), altered));
    var delivery = new ResultDelivery(new ResultDelivery.Result(a, b, a, input.trigger(), b, 0),
        new ResultDelivery.Target(b, new Revision("1")), input.inputDigest());
    assertThrows(IllegalArgumentException.class, () -> new PartitionUpdate.Output(delivery, changed));

    control.submit(a, first);
    history.remove(0);
    assertThrows(IllegalStateException.class, () -> new PartitionCoordinator(start, access, journal));
  }

  @Test void successfulLookupCannotGrantAnOldWorkerPermissionToResume() {
    var worker = new PartitionSubmission(permit, start);
    worker.begin(update);
    var reply = control.submit(a, first);
    var next = control.assign(1, control.head(), b);
    assertEquals(Action.RESTORE_COMMITTED, worker.resolve(reply, null, null));
    assertThrows(IllegalStateException.class, () -> worker.resume(
        new Authority(control.head(), next.permit()), control.head()));
    assertThrows(IllegalStateException.class, () -> worker.begin(update));
  }
}
