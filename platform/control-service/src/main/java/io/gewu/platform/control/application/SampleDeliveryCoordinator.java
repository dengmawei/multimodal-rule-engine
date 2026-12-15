package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleDelivery.*;

/** 经授权的控制面交付操作。Worker 无权派发或写入目标确认，网络调用均在事务之外。 */
public final class SampleDeliveryCoordinator {
  private final RunStartStore store;
  private final RunPreparationAuthority authority;
  private final SampleReceiptSink sink;

  public SampleDeliveryCoordinator(RunStartStore store,RunPreparationAuthority authority,SampleReceiptSink sink) {
    this.store=store;
    this.authority=authority;
    this.sink=sink;
  }

  public Summary summary(String bearer,String space,String request) {
    var actor=authority.authorize(bearer,space);
    return store.sampleDeliverySummary(actor,store.find(actor,request));
  }

  public Progress read(String bearer,String space,String request,String effectId) {
    var actor=authority.authorize(bearer,space);
    return store.readSampleDelivery(actor,store.find(actor,request),effectId);
  }

  public Progress advance(String bearer,String space,String request,String effectId,Mode mode) {
    var actor=authority.authorize(bearer,space);
    var run=store.find(actor,request);
    var original=store.authorizeSampleDelivery(actor,run,effectId,mode);
    var status=original.effect().progress();
    if (status.state()==State.ACKNOWLEDGED) return status;
    if (sink==null) throw new RunStartException("SAMPLE_DELIVERY_TARGET_DISABLED",409);
    if (!original.binding().target().equals(sink.target()))
      throw new RunStartException("SAMPLE_DELIVERY_TARGET_CHANGED",409);

    if (status.state()==State.UNKNOWN) {
      Receipt prior;
      try {
        // 已经可能产生效果时，优先查询原身份。结果仍未知时不分配新尝试。
        prior=sink.query(original);
      } catch (SampleReceiptSink.Unavailable unavailable) {
        return store.readSampleDelivery(actor,run,effectId);
      }
      if (prior!=null) return store.acknowledgeSampleDelivery(actor,run,original,prior);
    }
    var attempt=store.reserveSampleDelivery(actor,run,original,mode);
    if (attempt.effect().state()==State.ACKNOWLEDGED) return attempt.effect().progress();
    try {
      return store.acknowledgeSampleDelivery(actor,run,attempt,sink.put(attempt));
    } catch (SampleReceiptSink.Unavailable unavailable) {
      return store.readSampleDelivery(actor,run,effectId);
    }
  }
}
