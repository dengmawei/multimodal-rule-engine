package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** 对控制库导出的本轮原始许可和帧执行同许可重放。重放不得触发任何日志追加。 */
public final class PointReplay {
  public static void main(String[] args) throws Exception {
    var rows = Files.readAllLines(Path.of(args[0])).stream().map(line ->
        WorkerPreparationCodec.read(line.getBytes(StandardCharsets.UTF_8), Entry.class)).toList();
    var grant = rows.get(0).grant();
    var original = rows.stream().filter(item -> item.candidate() != null).findFirst().orElseThrow().candidate();
    var frame = original.frame();
    if (frame.outbox().size() != 2 || !frame.writer().equals(grant.permit())
        || !frame.writer().partition().version().value().equals("V4")) throw new AssertionError();

    var prefix = new Journal() {
      public void recover(Consumer<Entry> reader) { rows.forEach(reader); }
      public void append(Entry entry, Runnable check) { throw new AssertionError("重复追加"); }
      public void close() {}
    };
    var access = new Access() {
      public boolean canRead(Identity worker, Partition partition) { return grant.worker().equals(worker); }
      public boolean canWrite(Identity worker, Permit permit) { return grant.permit().equals(permit); }
      public Input accepted(Boundary before) { return frame.input(); }
    };
    try (var restored = new PartitionCoordinator(grant.inherited(), access, prefix, grant.permit().ownerEpoch() - 1)) {
      var before = restored.observe();
      var duplicate = restored.submit(grant.worker(), original);
      if (duplicate.outcome() != Outcome.COMMITTED || !before.equals(restored.observe())
          || !duplicate.requested().equals(frame.reference())) throw new AssertionError("重放改变原帧");
      System.out.println(WorkerPreparationCodec.write(duplicate));
    }
  }
}
