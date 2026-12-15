package io.gewu.platform.sdk;

/** 声明由宿主驱动的同步水位线回调。运行时仍需单独准入所声明的能力。 */
public interface WatermarkAware {
  void onWatermark(WatermarkEvent watermark, OutputCollector output);
}
