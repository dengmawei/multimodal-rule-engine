package io.gewu.platform.contracts;

import java.util.HashSet;
import java.util.List;

/** 控制侧从可恢复的原帧投影出的提交回执。回执自身不授予写权，也不证明目标已生效。 */
public record SamplingReceipt(
    int formatVersion, Identity spaceId, Identity runScope, Identity version,
    Identity stageId, Identity partitionId, long ownerEpoch, long commitSeq,
    long nextPosition, PackageDigest frameDigest, Identity sampleGroupId,
    Identity triggerId, List<Identity> outputIds) {
  public SamplingReceipt {
    if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    List.of(spaceId, runScope, version, stageId, partitionId, frameDigest, sampleGroupId);
    if (ownerEpoch < 1 || commitSeq < 1 || nextPosition < 1)
      throw new IllegalArgumentException("INVALID_COMMIT_BOUNDARY");

    // 组未齐时省略 triggerId。已触发也可能只更新状态，输出清单仍必填。
    outputIds = List.copyOf(outputIds);
    if ((triggerId == null && !outputIds.isEmpty()) || new HashSet<>(outputIds).size() != outputIds.size())
      throw new PointContractException("/outputIds", "INVALID_SAMPLING_OUTPUTS");
  }
}
