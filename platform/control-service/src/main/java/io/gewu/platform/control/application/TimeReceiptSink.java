package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.TimeDelivery;

/** 目标按原效果幂等写入。仅可信目标明确返回 ABSENT 时 query 才返回空。 */
public interface TimeReceiptSink {
  SampleDelivery.Target target();
  SampleDelivery.Receipt query(TimeDelivery.Work work);
  SampleDelivery.Receipt put(TimeDelivery.Work work);

  final class Unavailable extends RuntimeException {}
}
