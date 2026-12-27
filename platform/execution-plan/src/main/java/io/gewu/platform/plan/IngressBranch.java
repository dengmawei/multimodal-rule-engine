package io.gewu.platform.plan;

import io.gewu.platform.contracts.DataStreamContract;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.RuntimeWindow.Policy;
import io.gewu.platform.contracts.RuntimeWindow.ProgressSource;
import java.util.*;

/** 控制面冻结、Worker 复核的入口依赖。一个分支标识固定一个业务键和一份时间策略。 */
public record IngressBranch(
    StreamRef stream, Identity branchId, Identity subject, Policy policy,
    ProgressSource progress, long disorderMillis, long validForMillis, List<Input> inputs) {

  /** 同物理分区的不同设备不能互证进度。 */
  public record Lane(int partition, Identity device) {
    public Lane {
      Objects.requireNonNull(device);
      if (partition < 0) throw new IllegalArgumentException("INGRESS_PARTITION_INVALID");
    }
  }

  public record Input(Lane lane, List<Identity> points) {
    public Input {
      Objects.requireNonNull(lane);
      points = points.stream().distinct().sorted(Comparator.comparing(Identity::value)).toList();
      if (points.isEmpty()) throw new IllegalArgumentException("INGRESS_POINTS_REQUIRED");
    }
  }

  public IngressBranch {
    List.of(stream, branchId, subject, policy, progress);
    if (policy == Policy.STRICT && progress == ProgressSource.NONE)
      throw new IllegalArgumentException("TRUSTED_PROGRESS_REQUIRED");
    if (validForMillis <= 0 || disorderMillis < 0
        || progress != ProgressSource.BOUNDED_DISORDER && disorderMillis != 0
        || policy == Policy.TIMELY && progress != ProgressSource.NONE)
      throw new IllegalArgumentException("INGRESS_POLICY_INVALID");

    inputs = inputs.stream().sorted(Comparator.comparingInt((Input i) -> i.lane().partition())
        .thenComparing(i -> i.lane().device().value())).toList();
    if (inputs.isEmpty() || inputs.stream().map(Input::lane).distinct().count() != inputs.size())
      throw new IllegalArgumentException("INGRESS_DEPENDENCIES_INVALID");
  }

  public void requireSource(DataStreamContract parser, Set<Integer> partitions) {
    var declared = new HashSet<Identity>();
    parser.fields().forEach(field -> declared.add(field.pointCode()));
    if (!stream.equals(parser.ref()) || inputs.stream().anyMatch(input ->
        !partitions.contains(input.lane().partition()) || !declared.containsAll(input.points())))
      throw new IllegalArgumentException("INGRESS_SOURCE_MISMATCH");
  }
}
