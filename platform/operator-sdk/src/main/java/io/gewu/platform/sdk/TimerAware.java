package io.gewu.platform.sdk;

/** 宿主确认有效代次、到期时间与执行授权后，才调用该同步回调。 */
public interface TimerAware {
  void onTimer(TimerEvent timer, OutputCollector output);
}
