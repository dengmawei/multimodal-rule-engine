package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.PointUpdate;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.util.List;

/** 将已接管的单组更新冻结为分区提交材料。缺员也保留本泵的替换值，供后续按序恢复。 */
public final class PointCommit {
  private PointCommit() {}

  public record Mean(String groupId, double meanC) {}

  /** 从交接槽的 OUTPUT 取本组。调用方按原来源位置取回报文，控制侧另核对接管时冻结的摘要。 */
  public static PartitionUpdate freeze(Partition partition, long position, byte[] source,
      PointHandoff.BatchId batch, PointRouter.Step output, List<Target> targets) {
    if (!batch.run().equals(partition.runScope()) || !batch.source().equals(output.source()) || output.duplicate()) {
      throw new IllegalArgumentException("POINT_BATCH_MISMATCH");
    }

    var group = output.groups().stream()
        .filter(result -> partition.partitionId().equals(result.reading().snapshotRef().groupId()))
        .findFirst().orElseThrow(() -> new IllegalArgumentException("POINT_GROUP_MISSING"));
    if (!group.reading().reading().source().equals(batch.source())) {
      throw new IllegalArgumentException("POINT_PARTITION_MISMATCH");
    }
    return PointUpdate.freeze(partition, position, source, group, targets);
  }
}
