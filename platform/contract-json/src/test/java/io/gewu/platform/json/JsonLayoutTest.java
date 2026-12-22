package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class JsonLayoutTest {
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  private static String fixture(String file) throws IOException {
    return Files.readString(Path.of("src/test/resources/source-catalog").resolve(file)).strip();
  }

  @Test void matchesBothCatalogsWithoutChangingLogicalPointIdentity() throws IOException {
    for (var mode : List.of("single", "multi")) {
      var stream = codec.readStream(fixture("v2/" + mode + "/stream.json"));
      assertEquals(stream, codec.readStream(codec.writeStream(stream)));
      var rows = codec.parse(stream, 1, 100, fixture("v2/" + mode + "/message.json"));
      String base = mode.equals("single") ? "v1/local/" : "v1/hybrid/";
      var original = codec.readStream(fixture(base + "stream.json"));
      var expected = codec.parse(original, 1, 100, fixture(base + "message.json"));
      assertEquals(mode.equals("single") ? 1 : 2, rows.size());
      for (int i = 0; i < rows.size(); i++) {
        var row = rows.get(i);
        var old = expected.get(i);
        assertEquals(old.field(), row.field());
        assertEquals(old.value(), row.value());
        assertEquals(1767225600000L, row.timestampMillis());
        assertEquals("D001", row.deviceId().value());
        assertEquals(SourceCatalog.PointKey.of(old), SourceCatalog.PointKey.of(row));
        assertNotEquals(old.sampleId(), row.sampleId());
        assertEquals(new RecordPosition(stream.ref(), 1, 100), row.source());
      }
      assertThrows(UnsupportedOperationException.class, () -> stream.layout().valuePointers().clear());
      assertThrows(WireException.class, () -> codec.parse(original, 1, 100, fixture("v2/" + mode + "/message.json")));
    }
  }

  @Test void rejectsMissingWrongOrAmbiguousInputAtOriginalPointer() throws IOException {
    var single = codec.readStream(fixture("v2/single/stream.json"));
    var raw = fixture("v2/single/message.json");
    fails(single, fixture("v2/single/missing.json"), "/value");
    fails(single, raw.replace("inlet", "outlet"), "/point");
    fails(single, raw.replace("D001", ""), "/device");
    fails(single, raw.replace("1767225600000", "1.5"), "/time");
    fails(single, raw.replace("0.40", "\"0.40\""), "/value");
    fails(single, raw.replace("0.40", "null"), "/value");
    fails(single, raw.replace("0.40", "0,\"value\":1"), "");
    fails(single, raw + "{}", "");
    var multi = codec.readStream(fixture("v2/multi/stream.json"));
    fails(multi, fixture("v2/multi/missing.json"), "/data/p_out");
    fails(multi, fixture("v2/multi/message.json").replace("1.38", "true"), "/data/p_out");
    fails(multi, "{}", "/header/device");
    fails(multi, "{\"header\":{\"device\":\"D001\"}}", "/header/time");
  }

  private void fails(DataStreamContract stream, String raw, String pointer) {
    var error = assertThrows(WireException.class, () -> codec.parse(stream, 0, 1, raw));
    assertEquals(pointer, error.diagnostic().location().jsonPointer());
  }

  @Test void rejectsLayoutDriftAndResolvesEscapedPointers() throws IOException {
    var body = fixture("v2/single/stream.json");
    for (var invalid : List.of(body.replace("\"formatVersion\": 2", "\"formatVersion\": 1"),
        body.replace("pointCodePointer", "extra"), body.replace("\"inlet\":", "\"wrong\":"),
        body.replace("/value", "value"), body.replace("/value", "/time"),
        body.replace("/value", "/device/x"), body.replace("/value", "/bad~2escape"),
        fixture("v1/local/stream.json").replace("\"formatVersion\": 1", "\"formatVersion\": 2")))
      assertThrows(WireException.class, () -> codec.readStream(invalid));
    var escaped = codec.readStream(body.replace("/value", "/a~1b~0"));
    var reading = codec.parse(escaped, 0, 0, fixture("v2/single/message.json").replace("value", "a/b~"));
    assertEquals(new PublicValue.Float64Value(0.40), reading.get(0).value());
  }
}
