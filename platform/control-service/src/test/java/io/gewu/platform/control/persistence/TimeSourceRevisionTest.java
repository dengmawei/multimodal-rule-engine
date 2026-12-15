package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventContract.ChangeMode;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.InputProgress.SourceRevision;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TimeSourceRevisionTest {
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private static final TimestampValue EVENT_TIME = new TimestampValue(10, 0);
  private static final Identity DEVICE = new Identity("E1");

  @Test
  void fullDeviceUpdatesUseTheFrozenContractAndSurviveMaterialRoundTrip() {
    var request = request("lane-a", 1, update("event-a", DEVICE, "1", EVENT_TIME));
    assertDoesNotThrow(() -> InputProgress.requireDataContract(request, contract(ChangeMode.UPSERT)));
    var stored = InputProgress.Material.of("operation", request);
    assertEquals("event-a", stored.eventId());
    assertEquals(request, stored.request());
    assertRejected("TIME_INPUT_DATA_CONTRACT_INVALID",
        () -> InputProgress.requireDataContract(request, contract(ChangeMode.APPEND)));

    var wrongTime = request("lane-a", 1, update("event-b", DEVICE, "1", new TimestampValue(9, 0)));
    assertRejected("TIME_INPUT_DATA_CONTRACT_INVALID",
        () -> InputProgress.requireDataContract(wrongTime, contract(ChangeMode.UPSERT)));
    var wrongKey = request("lane-a", 1, update("event-b", new Identity("E2"), "1", EVENT_TIME));
    assertRejected("TIME_INPUT_DATA_CONTRACT_INVALID",
        () -> InputProgress.requireDataContract(wrongKey, contract(ChangeMode.UPSERT)));
  }

  @Test
  void oneDeviceStaysOnOneOrderedLaneAndSameTimeRevisionsAreNotCollapsed() {
    var first = new SourceRevision("operation", DEVICE.value(), "lane-a", 1);
    var second = new SourceRevision("operation", DEVICE.value(), "lane-a", 2);
    first.requireSuccessorOf(null);
    second.requireSuccessorOf(first);
    assertRejected("TIME_INPUT_REVISION_CONFLICT", () -> first.requireSuccessorOf(second));
    assertRejected("TIME_INPUT_REVISION_CONFLICT", () -> second.requireSuccessorOf(second));
    assertRejected("TIME_INPUT_REVISION_GAP", () -> second.requireSuccessorOf(null));
    assertRejected("TIME_INPUT_REVISION_GAP", () ->
        new SourceRevision("operation", DEVICE.value(), "lane-a", 4).requireSuccessorOf(second));
    assertRejected("TIME_INPUT_REVISION_LANE_MISMATCH", () ->
        new SourceRevision("operation", DEVICE.value(), "lane-b", 3).requireSuccessorOf(second));
  }

  private static EventContract contract(ChangeMode change) {
    return new EventContract(new Identity("equipment-status-v1"), Set.of("equipmentStatus"),
        Map.of("effectiveTime", new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null)),
        new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effectiveTime", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(change), change == ChangeMode.UPSERT ? List.of("entityKey") : List.of(),
            change == ChangeMode.UPSERT), Set.of("GOOD"));
  }

  private static InputProgress.Request request(String lane, long position, EventRecord event) {
    var cursor = new LanePosition(new Identity("source-partition"), 1, position, new Identity(lane), position);
    return new InputProgress.Request(new Revision("1"), new Input(Kind.DATA, cursor,
        new Identity("delivery-" + position), null, EVENTS.encode(event)));
  }

  private static EventRecord update(String eventId, Identity resultKey, String revision, TimestampValue effective) {
    return new EventRecord(new Identity(eventId), new OutputRecord("equipmentStatus", new TextValue(DEVICE.value()),
        EVENT_TIME, new ObjectValue(Map.of("effectiveTime", effective)), new Quality(Set.of("GOOD"), null, List.of()),
        new RecordChange.Upsert(resultKey, new Revision(revision))), Map.of());
  }

  private static void assertRejected(String expected, org.junit.jupiter.api.function.Executable action) {
    assertEquals(expected, assertThrows(RunStartException.class, action).code());
  }
}
