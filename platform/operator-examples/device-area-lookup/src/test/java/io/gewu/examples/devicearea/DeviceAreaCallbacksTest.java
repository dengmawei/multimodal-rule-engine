package io.gewu.examples.devicearea;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DeviceAreaCallbacksTest {
  @Test void secondObjectUsesSavedContinuationAndNeverReadsTheExternalServiceAgain() {
    var requests = new ArrayList<PublicValue>();
    var operator = new DeviceAreaOperator("asset-2026-12", (id, parameters, continuation) -> {
      assertEquals("device-area", id);
      requests.add(parameters);
      requests.add(continuation);
    });
    var key = new PublicValue.TextValue("D42");
    var timestamp = new PublicValue.TimestampValue(180, 123_000_000);
    var input = new OutputRecord("measurement", key, timestamp, new PublicValue.ObjectValue(Map.of()),
        new Quality(java.util.Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    operator.onEvent(new InputEvent("in", new EventRecord(new Identity("input-42"), input, Map.of())),
        (port, output) -> fail("意图轮次不能产生业务输出"));
    assertEquals(new PublicValue.ObjectValue(Map.of("deviceId", key,
        "dimensionRevision", new PublicValue.TextValue("asset-2026-12"))), requests.get(0));

    var recovered = new DeviceAreaOperator("asset-2026-12", (id, parameters, continuation) -> fail("重复外查"));
    var emitted = new ArrayList<OutputRecord>();
    recovered.onAsyncResult(new AsyncResultEvent("req-42", "device-area", AsyncResultEvent.Status.SUCCESS,
        new PublicValue.ObjectValue(Map.of("area", new PublicValue.TextValue("装配区"))), requests.get(1)),
        (port, output) -> { assertEquals("out", port); emitted.add(output); });
    assertEquals(1, emitted.size());
    var result = emitted.get(0);
    assertEquals(key, result.entityKey());
    assertEquals(timestamp, result.eventTime());
    assertEquals(new PublicValue.TextValue("装配区"), result.payload().values().get("area"));
    assertEquals(new PublicValue.TextValue("input-42"), result.payload().values().get("inputEventId"));

    recovered.onAsyncResult(new AsyncResultEvent("req-42", "device-area", AsyncResultEvent.Status.TIMEOUT,
        PublicValue.NullValue.INSTANCE, requests.get(1)), (port, output) -> emitted.add(output));
    assertFalse(emitted.get(1).payload().values().containsKey("area"));
    assertEquals(java.util.Set.of("UNKNOWN"), emitted.get(1).quality().flags());
  }
}
