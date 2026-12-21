package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** 对控制库导出的本轮原始许可和帧执行同许可重放。重放不得触发任何日志追加。 */
public final class PointReplay {
  public static void main(String[] args) throws Exception {
    if (args.length != 1 && args.length != 3) throw new IllegalArgumentException("需要日志文件或日志、Kafka 地址和主题");
    boolean fromKafka = args.length == 3;
    var rows = Files.readAllLines(Path.of(args[0])).stream().map(line ->
        WorkerPreparationCodec.read(line.getBytes(StandardCharsets.UTF_8), Entry.class)).toList();
    var grant = rows.get(0).grant();
    var frames = rows.stream().map(Entry::candidate).filter(Objects::nonNull).toList();
    var original = fromKafka ? reread(frames.get(frames.size() - 1), args[1], args[2]) : frames.get(0);
    var frame = original.frame();
    if (frame.outbox().size() != (fromKafka ? 1 : 2) || !frame.writer().equals(grant.permit())
        || !frame.writer().partition().version().value().equals(fromKafka ? "V3" : "V4")) {
      throw new AssertionError("目标数量、许可或版本与原分区不符");
    }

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

  /** 独立消费者按原来源和位置重读。只用已提交的增量及交付责任，拒绝重新执行均值或重发。 */
  private static PartitionUpdate.Candidate reread(PartitionUpdate.Candidate original, String broker, String topic) {
    var update = original.update();
    var trigger = update.input().trigger();
    var config = new Properties();
    config.setProperty("bootstrap.servers", broker);
    var source = new KafkaAcquisitionSource(config, Set.of(topic));
    var records = source.sample(topic, trigger.sourceInstance().value(), trigger.sourcePartition(), trigger.offset(), 1);
    if (records.size() != 1 || records.get(0).partition() != trigger.sourcePartition()
        || !records.get(0).position().equals(Long.toString(trigger.offset()))) throw new AssertionError("重读位置不符");
    var bytes = records.get(0).rawJson().getBytes(StandardCharsets.UTF_8);
    var replay = new PartitionUpdate(update.input(), PartitionUpdate.encode(bytes), update.delta(), update.outputs())
        .prepare(original.frame().writer(), original.frame().predecessor());
    if (!replay.equals(original)) throw new AssertionError("重读材料已变化");
    return replay;
  }
}
