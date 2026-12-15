package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EventRecordJsonCodecTest {
  private final EventRecordJsonCodec codec = new EventRecordJsonCodec();
  private static final Identity GROUP = new Identity("G1");
  private static final TimestampValue TIME = new TimestampValue(70, 0);
  private static final RecordChange.Upsert UPSERT = new RecordChange.Upsert(GROUP,
      new Revision("9007199254740993"));

  @Test void completeUpsertPreservesResultIdentityAndUnboundedRevisionText() {
    var record = event(UPSERT, Map.of("known", new BooleanValue(true)));
    var contract = contract(EventContract.ChangeMode.UPSERT, List.of("entityKey"), true);
    String body = codec.encode(record);
    assertTrue(body.contains("\"revision\":\"9007199254740993\""));
    assertEquals(record, codec.decode(body));
    assertEquals(body, codec.encode(codec.decode(body)));
    assertDoesNotThrow(() -> codec.requireContract(codec.decode(body), contract));
    assertThrows(WireException.class, () -> new AppendEventJsonCodec().decode(body));
    assertThrows(WireException.class, () -> codec.decode(body.replace("\"9007199254740993\"", "9007199254740993")));
    assertThrows(WireException.class, () -> codec.decode(body.replace("\"resultKey\":\"G1\",", "")));
  }

  @Test void rejectsPatchWrongResultKeyUnsupportedChangeAndMissingRequiredField() {
    var fields = Map.<String, PublicValue>of("known", new BooleanValue(true));
    var complete = contract(EventContract.ChangeMode.UPSERT, List.of("entityKey"), true);
    assertThrows(WireException.class, () -> codec.requireContract(event(UPSERT, fields),
        contract(EventContract.ChangeMode.UPSERT, List.of("entityKey"), false)));
    assertThrows(WireException.class, () -> codec.requireContract(event(
        new RecordChange.Upsert(new Identity("G2"), new Revision("1")), fields), complete));
    assertThrows(WireException.class, () -> codec.requireContract(event(UPSERT, Map.of()), complete));
    assertThrows(WireException.class, () -> codec.encode(event(new RecordChange.Delete(GROUP, new Revision("1")), fields)));
    assertThrows(WireException.class, () -> codec.requireContract(event(UPSERT, fields),
        contract(EventContract.ChangeMode.APPEND, List.of(), true)));
  }

  @Test void appendBytesMatchExistingSourceWire() {
    var record = event(new RecordChange.Append(), Map.of("known", new BooleanValue(true)));
    var legacy = new AppendEventJsonCodec().encode(record);
    assertEquals("""
        {"eventId":"e1","trace":{},"value":{"change":"APPEND","entityKey":{"data":{"value":"G1"},"kind":"text"},"eventTime":{"data":{"epochSeconds":"70","nanoAdjustment":0},"kind":"timestamp"},"payload":{"data":{"values":{"known":{"data":{"value":true},"kind":"boolean"}}},"kind":"object"},"quality":{"flags":["GOOD"],"origins":[]},"recordKind":"condition"}}
        """.strip(), legacy);
    assertEquals(legacy, codec.encode(record));
  }

  private static EventContract contract(EventContract.ChangeMode mode, List<String> resultFields, boolean complete) {
    return new EventContract(new Identity("condition"), Set.of("condition"),
        Map.of("known", new EventContract.Field(ValueType.Primitive.BOOLEAN, true, null, null)),
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(mode), resultFields, complete), Set.of("GOOD"));
  }

  private static EventRecord event(RecordChange change, Map<String, PublicValue> payload) {
    return new EventRecord(new Identity("e1"), new OutputRecord("condition", new TextValue(GROUP.value()), TIME,
        new ObjectValue(payload), new Quality(Set.of("GOOD"), null, List.of()), change), Map.of());
  }
}
