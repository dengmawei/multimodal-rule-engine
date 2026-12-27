package io.gewu.platform.sdk;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.RuntimeCommit.Action;
import java.util.Objects;

/** action 保留原登记身份，observedAtMillis 是固定运行时钟。空载荷和显式 NullValue 不合并。 */
public record TimerEventV2(Action action, long occurrence, PublicValue payload, long observedAtMillis) {
  public TimerEventV2 {
    Objects.requireNonNull(action);
    if (occurrence < 1) throw new IllegalArgumentException("INVALID_TIMER_OCCURRENCE");
  }
}
