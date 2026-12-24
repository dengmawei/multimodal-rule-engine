package io.gewu.platform.contracts;

import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import java.time.Instant;
import java.util.List;

/** 单点、单绑定内连续编号。失效撤回值，仍保留被撤回样本的原时间和实际失效时刻。 */
public record PointEvent(BusinessPointKey point, Revision binding, long position, Identity eventId,
                         String sampleTime, String effectiveAt, String expiresAt, String value,
                         String invalidReason, BusinessPointKey cause) {
  public PointEvent {
    List.of(point, binding, eventId);
    var sample = Instant.parse(sampleTime);
    var effective = Instant.parse(effectiveAt);
    var expiry = Instant.parse(expiresAt);
    if (position < 1 || !expiry.isAfter(sample) || effective.isBefore(sample)
        || (value == null) == (invalidReason == null)
        || value != null && (value.length() > 1024 || cause != null || !sample.equals(effective))
        || cause != null && !point.spaceId().equals(cause.spaceId())) {
      throw new IllegalArgumentException("INVALID_POINT_EVENT");
    }
    if (invalidReason != null) new Identity(invalidReason);
  }
}
