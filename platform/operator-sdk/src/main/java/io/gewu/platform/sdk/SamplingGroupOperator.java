package io.gewu.platform.sdk;

/** 宿主按冻结策略归组后只调用一次。输出和受管状态均由宿主在整轮成功后提交。 */
public interface SamplingGroupOperator extends Operator {
  void onSamplingGroup(SamplingGroup group, OutputCollector output);

  /** 旧宿主不能把组拆成多次单事件回调。 */
  @Override
  default void onEvent(InputEvent input, OutputCollector output) {
    throw new UnsupportedOperationException("SAMPLING_GROUP_REQUIRED");
  }
}
