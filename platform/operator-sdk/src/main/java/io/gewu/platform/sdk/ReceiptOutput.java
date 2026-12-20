package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.function.Consumer;

/** 汇只声明本轮逐目标意图。宿主负责提交、幂等交付和回执查证，不能将回调返回当成已送达。 */
public interface ReceiptOutput extends Operator {
  record Intent(Identity ruleVersion, Identity target, Revision bindingRevision, EventRecord result) {}

  void onResult(InputEvent input, Consumer<Intent> intents);

  @Override default void onEvent(InputEvent input, OutputCollector output) {
    throw new UnsupportedOperationException("SINK_REQUIRES_RECEIPT_COLLECTOR");
  }
}
