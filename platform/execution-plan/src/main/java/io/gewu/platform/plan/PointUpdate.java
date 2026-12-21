package io.gewu.platform.plan;

import static io.gewu.platform.plan.PartitionUpdate.encode;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import java.util.List;

/** 常驻路由与单机运行共用同一份分区增量及逐目标交付身份。 */
public final class PointUpdate {
  private PointUpdate() {}

  public record Mean(String groupId, double meanC) {}

  public static PartitionUpdate freeze(Partition partition, long position, byte[] source,
      PointGroup.Result group, List<Target> targets) {
    var member = group.reading();
    var origin = member.reading().source();
    var groupId = member.snapshotRef().groupId();
    if (!partition.spaceId().equals(member.snapshotRef().spaceId()) || !groupId.equals(partition.partitionId())) {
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
