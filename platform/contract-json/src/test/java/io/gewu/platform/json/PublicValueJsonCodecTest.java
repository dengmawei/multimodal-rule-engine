package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.ValueType.*;
import java.math.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PublicValueJsonCodecTest {
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();

  @Test
  void roundTripsExactValuesWithDeclaredWireTypes() {
    var type =
        new ObjectType(
            Map.of(
                "i",
                new FieldSpec(Primitive.INT64, true),
                "d",
                new FieldSpec(new DecimalType(24, 4), true),
                "n",
                new FieldSpec(new NullableType(Primitive.STRING), false),
                "missing",
                new FieldSpec(Primitive.STRING, false),
                "t",
                new FieldSpec(Primitive.TIMESTAMP, true)));
    String input =
        "{\"i\":\"9223372036854775807\",\"d\":\"12345678901234567890.1200\",\"n\":null,\"t\":{\"epochSeconds\":\"-1\",\"nanoAdjustment\":999999999}}";
    var result = (ObjectValue) codec.decode(input, type);
    assertEquals(Long.MAX_VALUE, ((Int64Value) result.field("i").value()).value());
    assertEquals(
        new BigDecimal("12345678901234567890.1200"),
        ((DecimalValue) result.field("d").value()).value());
    assertFalse(result.field("missing").present());
    assertEquals(NullValue.INSTANCE, result.field("n").value());
    assertEquals(result, codec.decode(codec.encode(result, type), type));
    assertTrue(codec.encode(result, type).contains("\"9223372036854775807\""));
  }

  @Test
  void rejectsCoercionAndReportsNestedPointer() {
    var t = new ObjectType(Map.of("a/b~", new FieldSpec(new ArrayType(Primitive.INT64), true)));
    var e =
        assertThrows(
            WireException.class, () -> codec.decode("{\"a/b~\":[\"1\",9007199254740993]}", t));
    assertEquals("/a~1b~0/1", e.diagnostic().location().jsonPointer());
    for (String s : List.of("\"9223372036854775808\"", "\"01\"", "\"+1\"", "\"-0\""))
      assertThrows(WireException.class, () -> codec.decode(s, Primitive.INT64));
    assertThrows(WireException.class, () -> codec.decode("1.0", Primitive.INT32));
    assertThrows(WireException.class, () -> codec.decode("\"1.234\"", new DecimalType(4, 2)));
    assertThrows(WireException.class, () -> codec.decode("null", Primitive.STRING));
  }

  @Test
  void canonicalStateBytesIgnoreObjectInsertionOrderAndKeepExactTypes() {
    var inner = new ObjectType(Map.of("z", new FieldSpec(Primitive.INT64, true),
        "a", new FieldSpec(new DecimalType(6, 2), true)));
    var schema = new ObjectType(Map.of("clock", new FieldSpec(Primitive.TIMESTAMP, true),
        "aggregate", new FieldSpec(inner, true)));
    var innerValue = new LinkedHashMap<String, PublicValue>();
    innerValue.put("z", new Int64Value(4));
    innerValue.put("a", new DecimalValue(new BigDecimal("24.00")));
    var fields = new LinkedHashMap<String, PublicValue>();
    fields.put("clock", new TimestampValue(1, 2));
    fields.put("aggregate", new ObjectValue(innerValue));

    String expected = "{\"aggregate\":{\"a\":\"24.00\",\"z\":\"4\"},"
        + "\"clock\":{\"epochSeconds\":\"1\",\"nanoAdjustment\":2}}";
    var value = new ObjectValue(fields);
    assertEquals(expected, codec.encodeCanonical(value, schema));
    assertEquals(expected, codec.encodeCanonical(codec.decode(expected, schema), schema));
    assertEquals(value, codec.decode(expected, schema));
    assertTrue(codec.encode(value, schema).startsWith("{\"clock\":"));
    String old = "{\"clock\":{\"nanoAdjustment\":2,\"epochSeconds\":\"1\"},"
        + "\"aggregate\":{\"z\":\"4\",\"a\":\"24.00\"}}";
    assertEquals(value, codec.decodeStored(old, schema));
    assertEquals(value, codec.decodeStored(expected, schema));
    for (String invalid : List.of(old.replace(":2", ": 2"), old.replace(":2", ":2e0"),
        old.replace("\"z\":\"4\"", "\"z\":\"4\",\"z\":\"4\""), old.replace("24.00", "24"))) {
      assertThrows(WireException.class, () -> codec.decodeStored(invalid, schema));
    }
  }

  @Test
  void rejectsDuplicateUnknownAndTrailingJson() {
    var t = new ObjectType(Map.of("x", new FieldSpec(Primitive.INT32, true)));
    for (String s : List.of("{\"x\":1,\"x\":2}", "{\"x\":1,\"other\":2}", "{\"x\":1} {}", "{}"))
      assertThrows(WireException.class, () -> codec.decode(s, t));
  }

  @Test
  void bytesAndTimestampAreExplicitNotGuessedStrings() {
    assertEquals(new BytesValue(new byte[] {1, 2}), codec.decode("\"AQI=\"", Primitive.BYTES));
    assertThrows(WireException.class, () -> codec.decode("\"AQI\"", Primitive.BYTES));
    assertEquals(new TextValue("123"), codec.decode("\"123\"", Primitive.STRING));
    assertThrows(
        WireException.class,
        () ->
            codec.decode(
                "{\"epochSeconds\":\"0\",\"nanoAdjustment\":1000000000}", Primitive.TIMESTAMP));
  }

  @Test
  void boundsPayloadAndRejectsWrongValueTypeOnEncode() {
    assertThrows(
        WireException.class,
        () -> codec.decode("\"" + "a".repeat(1_048_577) + "\"", Primitive.STRING));
    assertThrows(WireException.class, () -> codec.encode(new TextValue("5"), Primitive.INT64));
  }

  @Test
  void decimalStringBudgetIsCheckedBeforeArbitraryPrecisionConversion() {
    var error =
        assertThrows(
            WireException.class,
            () -> codec.decode("\"" + "9".repeat(100000) + "\"", new DecimalType(3, 3)));
    assertEquals("WIRE_LIMIT", error.diagnostic().code());
    assertEquals(
        new DecimalValue(new BigDecimal("0.001")),
        codec.decode("\"0.001\"", new DecimalType(3, 3)));
    assertEquals(
        new DecimalValue(new BigDecimal("0.000")),
        codec.decode("\"0.000\"", new DecimalType(3, 3)));
  }

  @Test
  void longUnknownFieldStillProducesStructuredDiagnostic() {
    String key = "a".repeat(30000);
    var error =
        assertThrows(
            WireException.class,
            () -> codec.decode("{\"" + key + "\":1}", new ObjectType(Map.of())));
    assertEquals("/" + key, error.diagnostic().location().jsonPointer());
  }
}
