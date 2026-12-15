package io.gewu.platform.json;

import io.gewu.platform.contracts.*;

/** 首批来源与运行记录复用公共值编码，APPEND 的事件身份由来源保留。 */
public final class AppendEventJsonCodec {
  private final EventRecordJsonCodec records = new EventRecordJsonCodec();

  public String encode(EventRecord event) {
    EventRecordJsonCodec.requireAppend(event);
    return records.encode(event);
  }

  public EventRecord decode(String body) {
    var event = records.decode(body);
    EventRecordJsonCodec.requireAppend(event);
    return event;
  }

  public void requireContract(EventRecord event,EventContract contract) {
    EventRecordJsonCodec.requireAppend(event);
    records.requireContract(event, contract);
  }
}
