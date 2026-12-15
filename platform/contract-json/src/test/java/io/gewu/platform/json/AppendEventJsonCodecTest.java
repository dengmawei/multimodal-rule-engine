package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class AppendEventJsonCodecTest {
  private final AppendEventJsonCodec codec = new AppendEventJsonCodec();

  @Test void retainsDecimalIntegerAndTimeWithoutInferringTextDuringRoundTrip() {
    var expected = event(new RecordChange.Append());
    String body = codec.encode(expected);
    assertTrue(body.contains("\"300.00\""));
    assertTrue(body.contains("\"9007199254740993\""));
    assertEquals(expected,codec.decode(body));
    assertEquals(body,codec.encode(codec.decode(body)));
  }

  @Test void rejectsUnknownChangeAndDuplicateFields() {
    var append = event(new RecordChange.Append());
    assertThrows(IllegalArgumentException.class,() -> codec.encode(event(new RecordChange.Upsert(new Identity("result"),new Revision("1")))));
    String body = codec.encode(append);
    assertThrows(WireException.class,() -> codec.decode(body.replace("\"APPEND\"","\"UPSERT\"")));
    assertThrows(WireException.class,() -> codec.decode("{\"eventId\":\"duplicate\","+body.substring(1)));
  }

  private EventRecord event(RecordChange change) {
    return new EventRecord(new Identity("c1"),new OutputRecord("measurement",new TextValue("D1"),
        new TimestampValue(1735689600,7),new ObjectValue(Map.of(
          "temperature",new DecimalValue(new BigDecimal("300.00")),"counter",new Int64Value(9007199254740993L))),
        new Quality(Set.of("ORIGINAL_VALID"),null,List.of()),change),Map.of());
  }
}
