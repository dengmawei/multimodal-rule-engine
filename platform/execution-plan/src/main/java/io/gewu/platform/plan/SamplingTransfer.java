package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionCommit.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 交接只传分区边界和责任索引。业务状态、点事件及尝试正文留在原日志。 */
public final class SamplingTransfer {
  private SamplingTransfer() {}

  /** 候选为空时只观测。冻结请求同时绑定原运行和已准备的候选。 */
  public record Query(SamplingActivation.Ack active, InitialUnitPreparation.Ready candidate) {}
  public record Responsibility(long epoch, ResultDelivery.Progress progress) {}
  public record Cut(Permit owner, Boundary start, Boundary head, Long lastPosition, boolean stateOnly,
                    List<Responsibility> deliveries) {
    public Cut {
      deliveries = List.copyOf(deliveries);
      if (!owner.partition().equals(head.partition()) || !head.partition().equals(start.partition())
          || head.commitSeq() < start.commitSeq() || head.nextPosition() < start.nextPosition()
          || (lastPosition == null) != start.equals(head)
          || lastPosition != null && (lastPosition < start.nextPosition() || lastPosition > head.nextPosition()))
        throw new IllegalArgumentException("INVALID_PARTITION_CUT");
    }
  }

  public record Report(Query query, List<Cut> cuts) {
    public Report { cuts = List.copyOf(cuts); }

    public void require(Query expected, List<Permit> permits) {
      if (!expected.equals(query) || !permits.equals(cuts.stream().map(Cut::owner).toList()))
        throw new IllegalArgumentException("PARTITIONS_INCOMPLETE");
    }

    public String digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8)).value();
    }
  }

  /** 版本改变保留原提交链。运行、阶段、逻辑分区任何一项变化均不属于原链。 */
  public static Boundary resume(Boundary head, Partition next) {
    var old = head.partition();
    if (!old.spaceId().equals(next.spaceId()) || !old.runScope().equals(next.runScope())
        || !old.stageId().equals(next.stageId()) || !old.partitionId().equals(next.partitionId()))
      throw new IllegalArgumentException("PARTITION_SCOPE_CHANGED");
    return new Boundary(next, head.commitSeq(), head.nextPosition(), head.frameDigest());
  }
}
