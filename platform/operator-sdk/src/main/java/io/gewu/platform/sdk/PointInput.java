package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;

/** 接入连接器持有位置与授权快照，算子只把已解析的点转换为图内事件。 */
public interface PointInput extends Operator {
  void onReading(DataStreamContract.Reading reading, AssetBindingSnapshot snapshot, OutputCollector output);

  @Override default void onEvent(InputEvent input, OutputCollector output) {
    throw new UnsupportedOperationException("SOURCE_REQUIRES_READING");
  }
}
