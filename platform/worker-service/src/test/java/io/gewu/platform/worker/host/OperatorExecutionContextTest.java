package io.gewu.platform.worker.host;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class OperatorExecutionContextTest {
  private static final PublicValue.TimestampValue CLOCK = new PublicValue.TimestampValue(0, 0);

  @Test
  void callbackExpiryAndCrossThreadAccessCannotChangeManagedState() throws Exception {
    var nodeId = new Identity("statistics");
    var key = new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
    var count = new StateDescriptor(nodeId, "count", StateDescriptor.Kind.VALUE, key,
        ValueType.Primitive.INT64, null, null, SampleState.CODEC_ID, new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(64, 1));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("event-time"), true, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"), new Identity("default"));
    var digest = PackageDigest.ofBytes(new byte[] {1});
    var node = new ResolvedNode(nodeId, "example.test.statistics", digest,
        new ConfigView(new PublicValue.ObjectValue(Map.of())), digest, new PortShape(List.of()),
        Map.of(), List.of(count), requirements, Map.of(), Set.of(), List.of());
    var context = new OperatorExecutionContext(new Identity("sample-run"), node);
    var handle = context.state().value(count);
    var original = new PublicValue.Int64Value(3);
    var attempted = new PublicValue.Int64Value(99);
    var workingState = new HashMap<String, String>();
    var device = new PublicValue.TextValue("D1");
    var event = new EventRecord(new Identity("e4"), new OutputRecord("measurement", device, CLOCK,
        new PublicValue.ObjectValue(Map.of()), Quality.unknown(), new RecordChange.Append()), Map.of());

    // 线程上仍有活动轮次时，另一线程也不能用同一声明句柄操作当前设备的状态。
    var otherThread = Executors.newSingleThreadExecutor();
    context.enter(event, CLOCK, workingState);
    var view = context.current();
    try {
      assertEquals(device, view.businessKey());
      handle.update(original);
      otherThread.submit(() -> {
        assertStateAccessRejected(handle, attempted);
        assertEquals("WORKER_CALLBACK_EXPIRED",
            assertThrows(IllegalStateException.class, view::businessKey).getMessage());
      }).get(5, TimeUnit.SECONDS);
      assertEquals(original, handle.read().value());
    } finally {
      context.exit();
      otherThread.shutdownNow();
    }

    assertEquals("WORKER_CALLBACK_EXPIRED",
        assertThrows(IllegalStateException.class, view::businessKey).getMessage());
    assertStateAccessRejected(handle, attempted);
    assertEquals(Map.of("count", SampleState.encode(count, original)), workingState);
  }

  private static void assertStateAccessRejected(StateAccess.ValueState handle, PublicValue attempted) {
    assertEquals("WORKER_NO_ACTIVE_STATE_CALLBACK",
        assertThrows(IllegalStateException.class, handle::read).getMessage());
    assertEquals("WORKER_NO_ACTIVE_STATE_CALLBACK",
        assertThrows(IllegalStateException.class, () -> handle.update(attempted)).getMessage());
    assertEquals("WORKER_NO_ACTIVE_STATE_CALLBACK",
        assertThrows(IllegalStateException.class, handle::clear).getMessage());
  }
}
