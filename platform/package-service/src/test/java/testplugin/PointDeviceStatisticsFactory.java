package testplugin;

import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.WatermarkAware;
import io.gewu.platform.sdk.WatermarkEvent;

/** 迁移联验的有界点时间适配。原有状态计算仍由 S2 算子负责。 */
public final class PointDeviceStatisticsFactory implements OperatorFactory {
  @Override
  public Operator create(ResolvedNode node, OperatorContext context) {
    return new BoundedStatistics(new DeviceStatisticsFactory().create(node, context));
  }

  public record BoundedStatistics(Operator delegate) implements Operator, WatermarkAware {
    @Override
    public void open() { delegate.open(); }

    @Override
    public void onEvent(InputEvent input, OutputCollector output) { delegate.onEvent(input, output); }

    @Override
    public void onWatermark(WatermarkEvent watermark, OutputCollector output) {
      // 每条有效采样已产生增量结果。结束时没有悬而未决的时间窗口。
    }

    @Override
    public void close() { delegate.close(); }
  }
}
