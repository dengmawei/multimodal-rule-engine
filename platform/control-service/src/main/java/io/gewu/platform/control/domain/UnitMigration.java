package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.TimeUnitPreparation;
import java.util.Map;

/** 一次 Unit 切换的持久责任。运行门和未迁移归属继续由原记录管理。 */
public record UnitMigration(String operationId, String migrationId, String stageId, String unitId,
    String targetPlacementId, long sourceEpoch, String sourceBranchId, String sourceSessionId,
    State state, String copiedEvidence, String frozenEvidence, Long frozenAtMillis, Long switchedAtMillis) {
  public static final String INITIAL_PLACEMENT = "initial";
  public enum State { PRECOPY, FROZEN, SWITCHED, CANCELLED }

  public record Request(String stageId, String unitId, String targetPlacementId, long expectedOwnerEpoch) {
    public Request {
      new Identity(stageId);
      new Identity(unitId);
      new Identity(targetPlacementId);
      if (expectedOwnerEpoch < 1) throw new IllegalArgumentException("UNIT_MIGRATION_OWNER_EPOCH_INVALID");
    }
  }

  public record Cut(FrameRef frame, Map<String, Long> sourceSettled, Map<String, Long> exchangeSettled) {
    public Cut {
      java.util.Objects.requireNonNull(frame);
      sourceSettled = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(sourceSettled));
      exchangeSettled = exchangeSettled == null ? Map.of() :
          java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(exchangeSettled));
    }
  }

  public record Step(UnitMigration migration, TimeUnitPreparation.Copy copy, StrictBasis strictBasis) {
    public Step(UnitMigration migration, TimeUnitPreparation.Copy copy) { this(migration, copy, null); }
  }

  /** 已确认前沿与尚未收到回执的批次分开记录。旧请求重试必须保持同一段材料。 */
  public record CopyCursor(TimeUnitPreparation.Ready confirmed, FrameRef pendingThrough, PackageDigest pendingDigest) {
    public CopyCursor {
      if ((pendingThrough == null) != (pendingDigest == null)) throw new IllegalArgumentException("UNIT_MIGRATION_COPY_CURSOR_INVALID");
    }
  }

  /** 严格异步的恢复材料由控制库保管，按原请求逐轮交给已准备的 Worker。 */
  public record StrictBasis(long processedPosition, long confirmedStateSeq, PackageDigest evidenceDigest) {}
  public record StrictReady(StrictBasis basis, InitialUnitPreparation.Ready target) {}
}
