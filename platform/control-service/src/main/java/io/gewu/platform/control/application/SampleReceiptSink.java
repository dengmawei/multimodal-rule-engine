package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.SampleDelivery.*;

/** 目标须能原子登记 effectId 与效果。query 返回 null 仅表示目标明确返回不存在。 */
public interface SampleReceiptSink {
  Target target();
  Receipt query(Work work);
  Receipt put(Work work);

  /** 结果未定。持久交付责任由协调器保管。 */
  final class Unavailable extends RuntimeException {}
}
