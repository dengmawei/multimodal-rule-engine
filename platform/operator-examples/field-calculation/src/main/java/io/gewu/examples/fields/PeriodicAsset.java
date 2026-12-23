package io.gewu.examples.fields;

import io.gewu.platform.sdk.SamplingEntry;

/** 定时能力独立准入。缺少定时服务时不能回退为逐报计算。 */
@SamplingEntry(packageId = "periodic-asset", packageVersion = "2.0.0", operatorType = "asset.periodic")
public final class PeriodicAsset extends SameAsset {
  @Override boolean periodic() { return true; }
}
