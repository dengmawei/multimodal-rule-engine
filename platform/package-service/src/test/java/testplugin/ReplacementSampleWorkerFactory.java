package testplugin;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;

/** 同类型独立包，保持事件契约，通过不同计算结果辨别实际加载的实现。 */
public final class ReplacementSampleWorkerFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node,OperatorContext context) {
    return SampleWorkerFactory.createBound(node,context,10);
  }
}
