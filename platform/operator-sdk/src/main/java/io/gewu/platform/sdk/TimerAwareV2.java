package io.gewu.platform.sdk;

/** 新入口与原 TimerAware 互斥。每次到期只进入一种回调。 */
public interface TimerAwareV2 {
  void onTimerV2(TimerEventV2 timer, OutputCollector output);
}
