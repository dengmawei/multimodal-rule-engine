package io.gewu.platform.worker.ingress;

import static io.gewu.platform.plan.PartitionUpdate.encode;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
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
    var member = group.reading();
    var origin = member.reading().source();
    var groupId = member.snapshotRef().groupId();
    if (!partition.spaceId().equals(member.snapshotRef().spaceId()) || !origin.equals(batch.source())) {
      throw new IllegalArgumentException("POINT_PARTITION_MISMATCH");
    }

    var trigger = new Trigger(origin.stream().sourceInstanceId(), origin.partition(), origin.position(),
        member.reading().field().pointCode(), groupId);
    var body = encode(source);
    var input = new Input(position, Math.incrementExact(position), trigger, PackageDigest.ofBytes(source));
    var delta = encode(WorkerPreparationCodec.write(PointGroup.Sample.of(member)).getBytes(UTF_8));
    if (group.mean().isEmpty()) return new PartitionUpdate(input, body, delta, List.of());

    var result = new Result(partition.spaceId(), partition.runScope(), partition.stageId(), trigger,
        new Identity("out"), 0);
    var mean = new Mean(groupId.value(), group.mean().getAsDouble());
    var payload = WorkerPreparationCodec.write(mean).getBytes(UTF_8);
    var digest = PackageDigest.ofBytes(payload);
    var outputs = targets.stream().map(target ->
        new PartitionUpdate.Output(new ResultDelivery(result, target, digest), encode(payload))).toList();
    return new PartitionUpdate(input, body, delta, outputs);
  }
}
