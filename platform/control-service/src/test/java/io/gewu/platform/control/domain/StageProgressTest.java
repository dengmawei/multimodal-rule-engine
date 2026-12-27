package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.StageProgress.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.json.WorkbenchJsonCodec;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.Commit;
import io.gewu.platform.json.WorkbenchObservation.Delivery;
import io.gewu.platform.plan.BackupObservation;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class StageProgressTest {
  private final Path fixtures = Path.of("../contract-json/src/test/resources");
  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();

  private Window window(String name) throws Exception {
    var json = Files.readString(fixtures.resolve("workbench/v2/" + name + ".json"));
    return Window.of((WorkbenchObservation) new WorkbenchJsonCodec().read(json).data());
  }

  private StageProgress snapshot(Window window, Long unresolved) {
    var ctx = window.context();
    var compute = new Compute(ctx.graph().spaceId(), ctx.runId(), "v1", "window", "p0", "8", 42,
        unresolved, null, null, null, null);
    return new StageProgress(window, null, compute, null, null, List.of(), null);
  }

  @Test void evidenceWaitUncommittedAndUnknownStayDistinct() throws Exception {
    for (String example : List.of("missing", "expired"))
      assertEquals(Set.of(Signal.MISSING_EVIDENCE), snapshot(window(example), null).signals());
    assertEquals(Set.of(Signal.WAITING), snapshot(window("complete-10"), null).signals());
    var complete = window("diagnostic");
    var ready = new Window(complete.context(), complete.branch(), complete.state(), null,
        complete.trustedThroughMillis(), Commit.NOT_COMMITTED, List.of());
    assertEquals(Set.of(Signal.NOT_COMMITTED), snapshot(ready, null).signals());
    assertEquals(Set.of(Signal.DELIVERY_UNKNOWN), snapshot(complete, null).signals());
    assertEquals(Set.of(Signal.DELIVERY_UNKNOWN, Signal.COMMIT_UNKNOWN), snapshot(complete, 43L).signals());
    assertEquals(Commit.COMMITTED, complete.computation());
    assertThrows(IllegalArgumentException.class, () -> snapshot(complete, 44L));
    assertThrows(IllegalArgumentException.class, () -> new Window(complete.context(), complete.branch(),
        complete.state(), null, complete.trustedThroughMillis(), Commit.NOT_COMMITTED, complete.attempts()));
  }

  @Test void originalFrameTimerDomainsAndReceiptConvergeIndependently() throws Exception {
    var path = fixtures.resolve("runtime/v2");
    var frame = codec.read(Files.readString(path.resolve("commit.json")), RuntimeCommit.class);
    var unknown = codec.read(Files.readString(path.resolve("lookup.json")), Lookup.class);
    var head = codec.reference(frame);
    var targets = JsonMapper.builder().build().readTree(Files.readString(path.resolve("targets.json")));
    var a = codec.read(targets.get("confirmedA").toString(), RuntimeDelivery.class);
    var b = codec.read(targets.get("unknownB").toString(), RuntimeDelivery.class);
    var answer = codec.read(targets.get("queriedB").toString(), RuntimeDelivery.class);
    assertEquals(head, unknown.requested());
    assertThrows(IllegalStateException.class, () -> StageProgress.attempt(frame, unknown, b));
    var committed = new Lookup(2, head, Outcome.COMMITTED);
    assertEquals(Delivery.CONFIRMED, StageProgress.attempt(frame, committed, a).receipt());
    var before = StageProgress.attempt(frame, committed, b);
    var after = StageProgress.attempt(frame, committed, b.reconcile(answer));
    assertEquals(Delivery.UNKNOWN, before.receipt());
    assertEquals(Delivery.CONFIRMED, after.receipt());
    assertEquals(before.original(), after.original());
    assertEquals(1, after.sendCount());
    assertEquals(14000L, after.confirmedAtMillis());

    assertEquals(new Timers(2, 0, 20000L, 15000L), Timers.from(frame.pendingActions(), null, 14999));
    assertEquals(1, Timers.from(frame.pendingActions(), null, 99999).due());
    assertEquals(2, Timers.from(frame.pendingActions(), 20000L, 15000).due());
    var authority = new Authority(head, 8, frame.permitId(), Map.of(), frame.stateFormat(), null);
    assertEquals(42, Compute.from(authority, null, 2L, 3L, 4L).committed());
    assertEquals(new Projection(null, 41L, 42L), Projection.from(head, null, frame.predecessor(), head));
    var conflict = new Boundary(head.partition(), 8, 42, frame.predecessor().frameDigest());
    assertThrows(IllegalArgumentException.class, () -> Projection.from(head, conflict, null, null));
    var other = new Partition(new Identity("other"), new Identity("run"), new Identity("v1"),
        new Identity("stage"), new Identity("p"));
    var wrong = new Boundary(other, 8, 40, head.frameDigest());
    assertThrows(IllegalArgumentException.class, () -> Projection.from(head, wrong, null, null));
  }

  @Test void rejectsForeignBackupAndNeverFillsMissingMetricsWithZero() throws Exception {
    var item = snapshot(window("complete-10"), null);
    assertNull(item.source());
    assertNull(item.backup());
    assertNull(item.compute().queue());
    var query = new BackupObservation.Query("worker", "demo", "other-source");
    var backup = new Backup(new BackupObservation(query, BackupObservation.State.ENABLED, 9900, null), null);
    assertThrows(IllegalArgumentException.class, () ->
        new StageProgress(item.window(), null, item.compute(), null, null, List.of(), backup));
    assertThrows(IllegalArgumentException.class, () -> new Destination("A", "1", new Lag(0, null, null), 1, 1, 0));
  }
}
