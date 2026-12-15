package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;

/** 活动回调的事件时间定时器句柄，注册和取消随本轮提交。 */
public interface TimerAccess {
  void register(Identity timerName, TimestampValue dueTime, PublicValue payload);

  void cancel(Identity timerName);
}
