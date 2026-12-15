package io.gewu.examples.devicearea;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 第一次回调只登记查询；第二次可在新 Worker 的新对象上完成，实例字段不保管业务进度。 */
final class DeviceAreaOperator implements Operator, AsyncResultAware, TimerAware {
  private static final Identity AUDIT = new Identity("lookup-audit");
  private final String revision;
  private final AsyncAccess requests;
  private final OperatorContext auditContext;

  DeviceAreaOperator(String revision, AsyncAccess requests) {
    this(revision, requests, null);
  }

  DeviceAreaOperator(String revision, AsyncAccess requests, OperatorContext auditContext) {
    this.revision = revision;
    this.requests = requests;
    this.auditContext = auditContext;
  }

  @Override public void open() {}
  @Override public void close() {}

  @Override
  public void onEvent(InputEvent input, OutputCollector output) {
    var record = input.event();
    if (!(record.entityKey() instanceof PublicValue.TextValue device)
        || !record.quality().flags().equals(Set.of("GOOD"))) {
      throw new IllegalArgumentException("DEVICE_AREA_VALID_DEVICE_SAMPLE_REQUIRED");
    }
    var version = new PublicValue.TextValue(revision);
    var parameters = new PublicValue.ObjectValue(Map.of("deviceId", device, DeviceAreaPlanner.REVISION, version));
    var continuation = new PublicValue.ObjectValue(Map.of("deviceId", device, DeviceAreaPlanner.REVISION, version,
        "inputEventId", new PublicValue.TextValue(record.eventId().value()),
        "eventTime", new PublicValue.TextValue(record.eventTime().instant().toString())));
    if (auditContext != null) {
      var due = record.eventTime().instant().plusSeconds(1);
      if (due.getNano() % 1_000_000 != 0) throw new IllegalArgumentException("DEVICE_AREA_AUDIT_MILLISECOND_REQUIRED");
      auditContext.timers().register(AUDIT, new PublicValue.TimestampValue(due.getEpochSecond(), due.getNano()), device);
    }
    requests.request(DeviceAreaPlanner.RESOURCE.value(), parameters, continuation);
  }

  @Override
  public void onTimer(TimerEvent timer, OutputCollector output) {
    // 定时回调留下独立的时间进度帧。已完成的查询结果仍只有一个业务输出。
    if (auditContext == null || !AUDIT.equals(timer.timerName())
        || !auditContext.current().businessKey().equals(timer.payload())) {
      throw new IllegalStateException("DEVICE_AREA_AUDIT_BINDING_MISMATCH");
    }
  }

  @Override
  public void onAsyncResult(AsyncResultEvent event, OutputCollector output) {
    var saved = (PublicValue.ObjectValue) event.continuation();
    if (!event.operationId().equals(DeviceAreaPlanner.RESOURCE.value())
        || !new PublicValue.TextValue(revision).equals(saved.values().get(DeviceAreaPlanner.REVISION))) {
      throw new IllegalArgumentException("DEVICE_AREA_CONTINUATION_BINDING_MISMATCH");
    }
    var payload = new LinkedHashMap<String, PublicValue>();
    payload.put("status", new PublicValue.TextValue(event.status().name()));
    payload.put("inputEventId", saved.values().get("inputEventId"));
    payload.put(DeviceAreaPlanner.REVISION, saved.values().get(DeviceAreaPlanner.REVISION));
    var quality = Quality.unknown();
    if (event.status() == AsyncResultEvent.Status.SUCCESS) {
      if (!(event.result() instanceof PublicValue.ObjectValue result)
          || !(result.values().get("area") instanceof PublicValue.TextValue area) || area.value().isBlank()) {
        throw new IllegalArgumentException("DEVICE_AREA_RESULT_INVALID");
      }
      payload.put("area", area);
      quality = new Quality(Set.of("GOOD"), null, List.of());
    }

    // 业务输出沿用来源事件时间，外部服务回包的墙钟时间不会改变下游窗口。
    var time = Instant.parse(((PublicValue.TextValue) saved.values().get("eventTime")).value());
    output.emit("out", new OutputRecord(DeviceAreaPlanner.OUTPUT, saved.values().get("deviceId"),
        new PublicValue.TimestampValue(time.getEpochSecond(), time.getNano()), new PublicValue.ObjectValue(payload),
        quality, new RecordChange.Append()));
  }
}
