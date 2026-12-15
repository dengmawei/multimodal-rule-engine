package io.gewu.platform.json;

import io.gewu.platform.contracts.PublicValue;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigurationJsonCodecTest {
  private final ConfigurationJsonCodec codec = new ConfigurationJsonCodec();

  @Test void canonicalObjectOrderAndNumbersRetainExactValuesAndArrayOrder() {
    var first = codec.canonicalize("""
        {"z":[2,1,null],"decimal":0.12345678901234567890123456789,"limit":9223372036854775807,"a":null}
        """);
    var reordered = codec.canonicalize("""
        {"limit":9223372036854775807.0,"decimal":0.123456789012345678901234567890,"a":null,"z":[2.0,1,null]}
        """);
    assertEquals(first, reordered);
    assertEquals(first,codec.canonicalize(first.json()));
    assertEquals(new BigDecimal("0.12345678901234567890123456789"),
        ((PublicValue.DecimalValue)first.value().values().get("decimal")).value());
    assertEquals(new BigDecimal("9223372036854775807"),
        ((PublicValue.DecimalValue)first.value().values().get("limit")).value());
    assertSame(PublicValue.NullValue.INSTANCE,first.value().values().get("a"));
    assertFalse(first.value().values().containsKey("absent"));
    assertNotEquals(codec.canonicalize("{\"z\":[2,1]}").fingerprint(),
        codec.canonicalize("{\"z\":[1,2]}").fingerprint());
  }

  @Test void rejectsInvalidOrUnboundedConfigurationBeforeProducingFingerprint() {
    for (String input : new String[]{"[]","{\"x\":1,\"x\":2}","{} {}",
        "{\"x\":1e999999}","{\"x\":\"\\ud800\"}","{\"x\":\"" + "x".repeat(65536) + "\"}"})
      assertThrows(WireException.class,() -> codec.canonicalize(input));
  }
}
