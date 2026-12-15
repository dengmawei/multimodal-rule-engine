package io.gewu.examples.devicearea;

import io.gewu.platform.sdk.*;

/** 端点的读写由连接器协议驱动。若运行时误把端点当普通计算节点，立即暴露派发错误。 */
public final class EndpointFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    return new Operator() {
      @Override public void open() {}
      @Override public void close() {}
      @Override public void onEvent(InputEvent input, OutputCollector output) {
        throw new IllegalStateException("LOOKUP_ENDPOINT_REQUIRES_CONNECTOR");
      }
    };
  }
}
