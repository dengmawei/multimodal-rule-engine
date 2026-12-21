package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointCommitTest {
  @Test void freezeGroupUpdatesIncludingWaitingMember() throws Exception {
    var fixtures = Path.of("../build-verification/src/test/resources");
    var space = new Identity("plant-a");
    var group = new Identity("G1");
    var snapshot = Files.readString(fixtures.resolve("point-contracts/v1/snapshot-1.json"));
    var ref = new SnapshotRef(space, group, new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var samples = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
    var updates = freeze(ref, snapshot, samples);
    Files.writeString(Path.of("target/point-updates.json"), WorkerPreparationCodec.write(updates));
  }

  // 联验宿主复用同一组接管断言，快照、空间和接入来源来自该轮已冻结的资产目录。
  static List<PartitionUpdate> freeze(SnapshotRef ref, String snapshot, List<String> samples) {
    var space = ref.spaceId();
    var group = ref.groupId();
    var scope = new ReadScope(space, Set.of(group));
    var plan = List.of(new PointRouter.Selection(snapshot, ref, 15_000));
    var router = new PointRouter(plan, scope);
    var partition = new Partition(space, new Identity("run-g1"), new Identity("V3"), new Identity("mean"), group);
    var targets = List.of(new ResultDelivery.Target(new Identity("A"), new Revision("7")));
    var updates = new ArrayList<PartitionUpdate>();
    var progress = PointHandoff.Progress.initial(partition.runScope(), router.planDigest(), Map.of(0, 700L));
    for (int i = 0; i < 4; i++) {
      var source = samples.get(i);
      // 第三个触发也用另一个路由会话从继承的两次更新计算，接管前后责任必须逐字节相同。
      var oldRouter = router;
      if (i == 2) router = new PointRouter(plan, scope);
      var message = router.parse(0, 700 + i, source);
      var prefix = new KafkaPointReader.Prefix(Map.of(0, 704L), List.of(message.source()), List.of(message));
      var slot = progress.receive(router, prefix, i == 3).associate(router);
      if (slot.stage() == PointHandoff.Stage.MEAN) slot = slot.calculate(router);
      var output = slot.output(router);
      var result = output.groups().get(0);
      var batch = slot.pending().id();
      var update = PointCommit.freeze(partition, 20 + i, source.getBytes(UTF_8), batch, output, targets);
      if (i == 2) {
        var late = progress.receive(oldRouter, prefix, false).associate(oldRouter).calculate(oldRouter);
        assertEquals(update, PointCommit.freeze(partition, 22, source.getBytes(UTF_8),
            late.pending().id(), late.output(oldRouter), targets));
        var stale = new PointHandoff.BatchId(new Identity("other"), batch.plan(), batch.source());
        assertThrows(IllegalArgumentException.class, () ->
            PointCommit.freeze(partition, 22, source.getBytes(UTF_8), stale, output, targets));
      }
      assertEquals(i == 0 ? 0 : 1, update.outputs().size());
      assertEquals(700 + i, update.input().trigger().offset());
      assertEquals(PointGroup.Sample.of(result.reading()),
          WorkerPreparationCodec.read(PartitionUpdate.decode(update.delta()), PointGroup.Sample.class));
      if (i > 0) {
        var payload = PartitionUpdate.decode(update.outputs().get(0).payload());
        assertEquals(new PointCommit.Mean("G1", 20 + 5 * i), WorkerPreparationCodec.read(payload, PointCommit.Mean.class));
      }
      updates.add(update);
      progress = slot.acknowledge(batch);
    }
    return updates;
  }
}
