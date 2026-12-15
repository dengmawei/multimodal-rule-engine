package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import java.util.List;
import java.util.Objects;

/** 工作台与控制面之间的内部协议。会话固定的材料、当前执行进度与受权样本分别传输。 */
public final class DebugRun {
  private DebugRun() {}

  public record Binding(String sessionId, String spaceId, String graphId, String graphRevision,
      String snapshotDigest, String planFingerprint, String fixtureDigest, String specDigest,
      String selectedNodeId) {
    public Binding {
      for (var id : List.of(sessionId, spaceId, graphId)) new Identity(id);
      new Revision(graphRevision);
      for (var digest : List.of(snapshotDigest, planFingerprint, fixtureDigest, specDigest)) new PackageDigest(digest);
      if (selectedNodeId != null) new Identity(selectedNodeId);
    }
  }

  public record Command(String commandId, long expectedVersion, Binding binding, DebugFixture fixture) {
    public Command {
      new Identity(commandId);
      Objects.requireNonNull(binding);
      if (expectedVersion < 0 || !fixture.digest().value().equals(binding.fixtureDigest())) {
        throw new IllegalArgumentException("DEBUG_COMMAND_BINDING_INVALID");
      }
    }
  }

  public record Status(Binding binding, long version, int driverCursor, String phase, String operationId,
      String runScope, String waitReason, String releaseState, Long clockMillis) {
    public Status(Binding binding, long version, int driverCursor, String phase, String operationId,
        String runScope, String waitReason, String releaseState) {
      this(binding,version,driverCursor,phase,operationId,runScope,waitReason,releaseState,null);
    }
    public Status {
      Objects.requireNonNull(binding);
      if (version < 0 || driverCursor < 0) throw new IllegalArgumentException("DEBUG_PROGRESS_INVALID");
      new Identity(phase);
      new Identity(releaseState);
      if (operationId != null) new Identity(operationId);
      if (runScope != null) new Identity(runScope);
    }
  }

  public record Effect(String effectId, String nodeId, String trigger, String eventPayload) {
    public Effect { Objects.requireNonNull(effectId); Objects.requireNonNull(eventPayload); }
  }

  /** 空值表示当前执行协议未提供该项证据；零只用于权威计数已知为零。 */
  public record Evidence(Long admitted, Long settled, Long committedFrames, Long confirmedFrames,
      Integer heldReferences, Integer releasedReferences) {}

  public record Observation(Status status, String execution, String businessCompleteness, String captureCompleteness,
      long totalEffects, boolean truncated, List<Effect> effects, List<String> limitations, Evidence evidence) {
    public Observation(Status status, String execution, String businessCompleteness, String captureCompleteness,
        long totalEffects, boolean truncated, List<Effect> effects, List<String> limitations) {
      this(status,execution,businessCompleteness,captureCompleteness,totalEffects,truncated,effects,limitations,null);
    }
    public Observation {
      Objects.requireNonNull(status);
      for (var label : List.of(execution, businessCompleteness, captureCompleteness)) new Identity(label);
      effects = List.copyOf(effects);
      limitations = List.copyOf(limitations);
      if (effects.size() > 100 || totalEffects < effects.size()
          || effects.stream().map(Effect::effectId).distinct().count() != effects.size()) {
        throw new IllegalArgumentException("DEBUG_CAPTURE_EVIDENCE_INVALID");
      }
    }
  }
}
