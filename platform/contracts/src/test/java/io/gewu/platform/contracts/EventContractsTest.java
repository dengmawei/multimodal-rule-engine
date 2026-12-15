package io.gewu.platform.contracts;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class EventContractsTest {
  @Test
  void updateModeDoesNotSilentlyGrantTombstoneSupport() {
    var noDelete =
        new EventContract.ChangeSemantics(
            Set.of(EventContract.ChangeMode.UPSERT), List.of("deviceId"), true);
    assertFalse(noDelete.deletesAllowed());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EventContract.ChangeSemantics(
                Set.of(EventContract.ChangeMode.APPEND), List.of(), true, true));
    var requirement =
        new PortContract.EventRequirement(
            Set.of("measurement"),
            Set.of(EventContract.ChangeMode.UPSERT),
            EventContract.TimeDomain.EVENT_TIME,
            List.of(),
            Set.of("ORIGINAL_VALID"),
            true);
    assertFalse(requirement.acceptsDeletes());
  }

  static PublicValue.ObjectValue payload() {
    return new PublicValue.ObjectValue(Map.of("temperature", new PublicValue.Int32Value(20)));
  }

  @Test
  void outputHasNoTransportEventIdAndInputAddsTheAssignedIdentity() {
    var value =
        new OutputRecord(
            "measurement",
            new PublicValue.TextValue("device-1"),
            new PublicValue.TimestampValue(10, 0),
            payload(),
            new Quality(Set.of("ORIGINAL_VALID"), null, List.of()),
            new RecordChange.Append());
    var input =
        new EventRecord(
            new Identity("source-event-1"), value, Map.of("source", new Identity("source-a")));
    assertEquals(value, input.value());
    assertTrue(
        Arrays.stream(OutputRecord.class.getRecordComponents())
            .noneMatch(c -> c.getName().equals("eventId")));
  }

  @Test
  void revisionAndRetractionIdentityAreExplicitAndNullIsNotDelete() {
    var upsert = new RecordChange.Upsert(new Identity("result"), new Revision("9007199254740993"));
    assertEquals("9007199254740993", upsert.revision().value());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RecordChange.Retract(
                new Identity("same"), new Identity("same"), new Identity("result")));
    assertThrows(
        NullPointerException.class, () -> new RecordChange.Delete(new Identity("result"), null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OutputRecord(
                "measurement",
                PublicValue.NullValue.INSTANCE,
                new PublicValue.TimestampValue(0, 0),
                payload(),
                Quality.unknown(),
                new RecordChange.Append()));
  }

  @Test
  void qualityAndTraceAreImmutableAndUnknownIsNotGood() {
    var marks = new HashSet<>(Set.of("SYNTHETIC", "ESTIMATED"));
    var q = new Quality(marks, "linear-interpolation", List.of(new Identity("origin")));
    marks.clear();
    assertEquals(2, q.flags().size());
    assertEquals(Set.of("UNKNOWN"), Quality.unknown().flags());
    assertThrows(UnsupportedOperationException.class, () -> q.flags().add("ORIGINAL_VALID"));
    assertThrows(IllegalArgumentException.class, () -> new Quality(Set.of(), null, List.of()));
  }

  @Test
  void upsertContractRequiresResultIdentityAndDoesNotImplyCompleteChanges() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EventContract.ChangeSemantics(
                Set.of(EventContract.ChangeMode.UPSERT), List.of(), false));
    var changes =
        new EventContract.ChangeSemantics(
            Set.of(EventContract.ChangeMode.APPEND), List.of(), false);
    assertFalse(changes.completeChanges());
  }

  @Test
  void fieldsUnitsAndKeysAreFrozenAndTimePrecisionIsExplicit() {
    var fields = new LinkedHashMap<String, EventContract.Field>();
    fields.put(
        "payload.temperature",
        new EventContract.Field(ValueType.Primitive.INT32, true, "Cel", "temperature"));
    var c =
        new EventContract(
            new Identity("temperature-v1"),
            Set.of("measurement"),
            fields,
            new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("key-v1")),
            new EventContract.TimeSemantics(
                EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000L, Map.of()),
            new EventContract.ChangeSemantics(
                Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
            Set.of("ORIGINAL_VALID"));
    fields.clear();
    assertEquals(1, c.fields().size());
    assertEquals("Cel", c.fields().get("payload.temperature").unit());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EventContract.TimeSemantics(
                EventContract.TimeDomain.EVENT_TIME, null, 1, Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EventContract.TimeSemantics(
                EventContract.TimeDomain.EVENT_TIME, "eventTime", 0, Map.of()));
  }

  @Test
  void portCardinalityIsAboutEdgesAndDirectionIsExplicit() {
    assertThrows(IllegalArgumentException.class, () -> new PortContract.Cardinality(2, 1));
    var requirement =
        new PortContract.EventRequirement(
            Set.of("measurement"),
            Set.of(EventContract.ChangeMode.APPEND),
            EventContract.TimeDomain.EVENT_TIME,
            List.of(
                new PortContract.FieldRequirement(
                    "payload.temperature", ValueType.Primitive.INT32, false)),
            Set.of("ORIGINAL_VALID"),
            true);
    var p =
        new PortContract(
            "input",
            PortContract.Direction.INPUT,
            "measurement",
            new PortContract.Cardinality(1, 1),
            requirement,
            PortContract.OutputRule.NONE,
            null);
    assertEquals(1, p.connections().max());
    assertEquals(PortContract.Direction.INPUT, p.direction());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PortContract(
                "output",
                PortContract.Direction.OUTPUT,
                "measurement",
                new PortContract.Cardinality(0, 10),
                requirement,
                PortContract.OutputRule.INHERIT,
                null));
  }
}
