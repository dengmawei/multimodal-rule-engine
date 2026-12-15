package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import java.util.Objects;

/**
 * 定时器到期事实。宿主依据绑定的时间协议检查到期精度，再派发回调。
 * payload 缺省与显式 NullValue 保持区分。
 */
public record TimerEvent(
    Identity timerName, TimestampValue dueTime, long generation, long occurrence, PublicValue payload) {
  public TimerEvent {
    Objects.requireNonNull(timerName);
    Objects.requireNonNull(dueTime);
    if (generation < 1 || occurrence < 1) {
      throw new IllegalArgumentException("定时器代次和触发序号必须为正。");
    }
  }
}
