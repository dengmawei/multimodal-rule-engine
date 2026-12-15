package io.gewu.examples.groupalarm;

import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OutputCollector;
import java.util.function.BiConsumer;

/** 无状态节点不持有运行状态。连接器入口由 Worker 的固定绑定执行。 */
record StatelessOperator(BiConsumer<InputEvent, OutputCollector> work) implements Operator {
  static final StatelessOperator HOST_CONNECTOR = new StatelessOperator((input, output) -> {
    throw new IllegalStateException("TEMPERATURE_ENDPOINT_REQUIRES_HOST_CONNECTOR");
  });

  @Override public void open() {}

  @Override public void onEvent(InputEvent input, OutputCollector output) {
    work.accept(input, output);
  }

  @Override public void close() {}
}
