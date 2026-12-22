package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * 一个节点、一个业务键已获准计算的有序输入。组身份由宿主据原始位置与归组规则分配，
 * 不以时间或值合并。实体键仍属于原事件，可能与分区后的业务键不同。
 */
public record SamplingGroup(Identity nodeId, Identity groupId, SamplingEvent sampling, List<InputEvent> inputs) {
  public SamplingGroup {
    Objects.requireNonNull(nodeId);
    Objects.requireNonNull(groupId);
    if (!sampling.triggersCalculation()) throw new IllegalArgumentException("SAMPLING_GROUP_INCOMPLETE");
    inputs = List.copyOf(inputs);
    if (inputs.isEmpty() || inputs.size() > 256)
      throw new IllegalArgumentException("SAMPLING_GROUP_SIZE");

    var seen = new HashSet<Source>();
    for (var input : inputs) {
      if (!seen.add(new Source(input.inputPortId(), input.event().eventId())))
        throw new IllegalArgumentException("SAMPLING_DUPLICATE_INPUT");
    }
  }

  public PublicValue.TextValue businessKey() {
    return new PublicValue.TextValue(sampling.rule().subjectId().value());
  }

  private record Source(String portId, Identity eventId) {}
}
