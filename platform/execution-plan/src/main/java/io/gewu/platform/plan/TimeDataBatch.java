package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import java.util.HashSet;
import java.util.List;

/** 同一准备命令下连续 DATA 的计算请求。每条回执仍指向独立帧。 */
public record TimeDataBatch(List<TimeExecutionWork.Dispatch> rounds) {
  public static final int MAX_ROUNDS = 8;

  public TimeDataBatch {
    rounds = List.copyOf(rounds);
    if (rounds.size() < 2 || rounds.size() > MAX_ROUNDS) {
      throw new IllegalArgumentException("TIME_DATA_BATCH_SIZE_INVALID");
    }
    var first = rounds.get(0);
    var initial = first.work().round();
    if (initial.kind() != ExecutionRound.Kind.DATA) {
      throw new IllegalArgumentException("TIME_DATA_BATCH_SCOPE_INVALID");
    }

    var owner = initial.binding();
    var lane = initial.input().position();
    var units = new HashSet<Identity>();
    for (int index = 0; index < rounds.size(); index++) {
      var dispatch = rounds.get(index);
      var round = dispatch.work().round();
      var binding = round.binding();
      if (round.kind() != ExecutionRound.Kind.DATA || !first.commandId().equals(dispatch.commandId())
          || !first.sessionId().equals(dispatch.sessionId()) || !first.commandDigest().equals(dispatch.commandDigest())
          || !first.layoutDigest().equals(dispatch.layoutDigest()) || !owner.runId().equals(binding.runId())
          || !owner.runScope().equals(binding.runScope()) || !owner.stageId().equals(binding.stageId())
          || !owner.runSpecFingerprint().equals(binding.runSpecFingerprint())
          || !owner.timeProfile().equals(binding.timeProfile()) || !units.add(binding.unitId())) {
        throw new IllegalArgumentException("TIME_DATA_BATCH_SCOPE_INVALID");
      }

      var position = round.input().position();
      if (!lane.laneId().equals(position.laneId()) || !lane.sourcePartition().equals(position.sourcePartition())
          || lane.sourceEpoch() != position.sourceEpoch()
          || position.laneSequence() - lane.laneSequence() != index
          || position.sourcePosition() - lane.sourcePosition() != index) {
        throw new IllegalArgumentException("TIME_DATA_BATCH_POSITION_INVALID");
      }
    }
  }

  public record Result(List<ExecutionFrame> frames) {
    public Result {
      frames = List.copyOf(frames);
      if (frames.size() < 2 || frames.size() > MAX_ROUNDS) {
        throw new IllegalArgumentException("TIME_DATA_BATCH_RESULT_SIZE_INVALID");
      }
    }
  }
}
