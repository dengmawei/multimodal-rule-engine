package io.gewu.platform.control.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** 两份独立分区日志验证工作台所读的真实投影。起始交接决定和授权由夹具提供。 */
class TransferProjectionTest {
  private final Identity worker = new Identity("worker");
  private final byte[] source = "pressure".getBytes(UTF_8);
  private final PackageDigest digest = PackageDigest.ofBytes(source);
  private final Input accepted = new Input(53, 54,
      new Trigger(new Identity("pumps"), 0, 53, new Identity("P061"), new Identity("pressure")), digest);

  private static class Log implements Journal {
    final List<Entry> entries = new ArrayList<>();
    public void recover(Consumer<Entry> reader) { entries.forEach(reader); }
    public void append(Entry entry, Runnable check) {
      check.run();
      entries.add(entry);
    }
    public void close() {}
  }

  private PartitionCoordinator open(String id, long position, Log log) {
    var key = new Partition(new Identity("plant"), new Identity("run"), new Identity("V4"),
        new Identity("pressure"), new Identity(id));
    var start = new Boundary(key, 0, position, digest);
    var access = new Access() {
      public boolean canRead(Identity caller, Partition p) { return worker.equals(caller) && key.equals(p); }
      public boolean canWrite(Identity caller, Permit permit) {
        return canRead(caller, permit.partition()) && permit.ownerEpoch() == 2;
      }
      public Input accepted(Boundary before) {
        return id.equals("p0") && before.equals(start) ? accepted : null;
      }
    };
    var control = new PartitionCoordinator(start, access, log, 1);
    if (control.owner() == null) control.assign(1, start, worker);
    return control;
  }

  @Test void stateOnlyHeadSurvivesReopenWithoutMovingSibling() {
    var log = new Log();
    var delta = PartitionUpdate.encode("P061=0.4".getBytes(UTF_8));
    var update = new PartitionUpdate(accepted, PartitionUpdate.encode(source), delta, List.of());
    PartitionUpdate.Candidate original;
    try (var p0 = open("p0", 53, log)) {
      original = update.prepare(p0.owner().permit(), p0.head());
      assertEquals(Outcome.COMMITTED, p0.submit(worker, original).outcome());
    }

    try (var p0 = open("p0", 53, log); var p1 = open("p1", 38, new Log())) {
      assertEquals(Outcome.COMMITTED, p0.lookup(worker, original.frame()).outcome());
      assertEquals(Outcome.COMMITTED, p0.submit(worker, original).outcome());
      assertEquals(2, log.entries.size()); // 一份许可和一帧，重放不追加
      assertEquals(delta, p0.committed(1).update().delta());
      assertTrue(p0.observe().deliveries().isEmpty());
      var first = PointSessions.partitionProgress(p0, p0.observe());
      var second = PointSessions.partitionProgress(p1, p1.observe());
      assertEquals("53", first.get("lastPosition"));
      assertEquals(true, first.get("stateOnly"));
      assertEquals("54", first.get("nextPosition"));
      assertEquals("38", second.get("nextPosition"));
      assertFalse(second.containsKey("lastPosition"));
      System.out.println("Partition heads " + ControlJson.write(List.of(first, second)));
    }
  }
}
