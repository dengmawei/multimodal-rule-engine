package io.gewu.platform.plan;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** 迁移预复制只传可核验的状态材料。通过该协议既不执行算子，也不授予新归属。 */
public final class TimeUnitPreparation {
  public static final int MAX_FRAMES = 64;
  private TimeUnitPreparation() {}

  public record Copy(Identity migrationId, Binding source, String businessKey, FrameRef after,
      TimeReplayBase replayBase, List<ExecutionFrame> frames, FrameRef through,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long assignmentRevision) {
    public Copy(Identity migrationId, Binding source, String businessKey, FrameRef after,
        TimeReplayBase replayBase, List<ExecutionFrame> frames, FrameRef through) {
      this(migrationId, source, businessKey, after, replayBase, frames, through, null);
    }

    public Copy {
      Objects.requireNonNull(migrationId);
      Objects.requireNonNull(source);
      Objects.requireNonNull(through);
      frames = List.copyOf(frames);
      if (assignmentRevision != null && assignmentRevision < 1
          || Objects.requireNonNull(businessKey).isBlank() || frames.size() > MAX_FRAMES
          || replayBase != null && after != null || replayBase == null && frames.isEmpty()) {
        throw new IllegalArgumentException("TIME_UNIT_COPY_REQUEST_INVALID");
      }
      if (after != null && !after.sameUnit(source)) throw new IllegalArgumentException("TIME_UNIT_COPY_UNIT_MISMATCH");

      var prior = after;
      long epoch = 0;
      if (replayBase != null) {
        var anchor = replayBase.anchor();
        if (!businessKey.equals(replayBase.businessKey())) throw new IllegalArgumentException("TIME_UNIT_COPY_KEY_MISMATCH");
        epoch = requireUnit(source, anchor, epoch);
        prior = anchor.reference();
      }
      for (var frame : frames) {
        epoch = requireUnit(source, frame, epoch);
        long priorSequence = prior == null ? 0 : prior.stateSeq();
        if (!Objects.equals(prior, frame.round().predecessor())
            || frame.stateSeq() != Math.incrementExact(priorSequence)) {
          throw new IllegalArgumentException("TIME_UNIT_COPY_FRAME_GAP");
        }
        prior = frame.reference();
      }
      if (!through.equals(prior)) throw new IllegalArgumentException("TIME_UNIT_COPY_FRONTIER_MISMATCH");
    }

    private static long requireUnit(Binding source, ExecutionFrame frame, long priorEpoch) {
      var binding = frame.round().binding();
      if (!frame.reference().sameUnit(source) || !binding.runId().equals(source.runId())
          || !binding.runSpecFingerprint().equals(source.runSpecFingerprint())
          || !binding.timeProfile().equals(source.timeProfile())
          || binding.ownerEpoch() < priorEpoch || binding.ownerEpoch() > source.ownerEpoch()) {
        throw new IllegalArgumentException("TIME_UNIT_COPY_UNIT_MISMATCH");
      }
      return binding.ownerEpoch();
    }

    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(StandardCharsets.UTF_8));
    }

    public Copy previousWire() {
      return assignmentRevision == null ? this : new Copy(migrationId, source, businessKey, after, replayBase, frames, through);
    }
  }

  public record Dispatch(String commandId, String sessionId, String commandDigest, String layoutDigest, Copy copy) {
    public Dispatch {
      new Identity(commandId);
      new Identity(sessionId);
      new PackageDigest(commandDigest);
      new PackageDigest(layoutDigest);
      Objects.requireNonNull(copy);
    }
  }

  public record Ready(String commandId, String sessionId, Identity migrationId, FrameRef through,
      PackageDigest copyDigest) {}
}
