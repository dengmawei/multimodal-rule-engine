package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import java.util.Objects;

/** 普通推进提供目标 W。终结轮次保留有限终点 H 和发布时间 P，不凭空创建 W。 */
public record WatermarkEvent(
    Identity profile, TimestampValue watermark, boolean terminal,
    TimestampValue analysisEnd, TimestampValue publicationTime) {
  public WatermarkEvent {
    Objects.requireNonNull(profile);
    if (!terminal && (watermark == null || analysisEnd != null || publicationTime != null)) {
      throw new IllegalArgumentException("普通水位线仅提供目标 W。");
    }
    if (terminal && (analysisEnd == null || publicationTime == null
        || publicationTime.instant().isBefore(analysisEnd.instant())
        || (watermark != null && !publicationTime.instant().isAfter(watermark.instant())))) {
      throw new IllegalArgumentException("有界终结需提供有效的 H、P，且 P 必须晚于已发布水位线。");
    }
    if (NodeRequirements.Time.usesMilliseconds(profile)) {
      requireMillisecondPrecision(watermark);
      requireMillisecondPrecision(analysisEnd);
      requireMillisecondPrecision(publicationTime);
    }
  }

  private static void requireMillisecondPrecision(TimestampValue value) {
    if (value != null && value.nanoAdjustment() % NodeRequirements.Time.POINT_EVENT_TIME_QUANTUM_NANOS != 0) {
      throw new IllegalArgumentException("水位线和有界收尾时间必须精确对齐到毫秒。");
    }
  }
}
