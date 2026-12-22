package io.gewu.platform.json;

import static io.gewu.platform.contracts.SamplingEvent.Policy.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.SamplingEvent.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class SamplingEventJsonCodecTest {
  private final SamplingEventJsonCodec codec = new SamplingEventJsonCodec();
  private final DataStreamContract stream;
  private final List<RawRecord> records;
  private final Rule rule;

  SamplingEventJsonCodecTest() throws IOException {
    stream = new DataStreamJsonCodec().readStream(resource("stream.json"));
    records = resource("records.jsonl").lines().map(new SourceCatalogJsonCodec()::readRecord).toList();
    rule = new Rule(new DeviceKey(Source.of(stream.ref()), new Identity("D001")),
        new Identity("P001"), COMPLETE_AT_TIME, Set.of(new Identity("inlet"), new Identity("outlet")));
  }

  private String resource(String file) throws IOException {
    try (var input = getClass().getResourceAsStream("/source-catalog/v1/hybrid/" + file)) {
      return new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private SamplingEvent event(Report report) {
    return rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
  }

  @Test
  void rereadUsesOriginalOffsetAndChangedBytesOrParserCannotReplaceHistory() {
    var raw = records.get(0);
    var first = codec.report(stream, raw);
    var saved = codec.readEvent(codec.writeEvent(event(first)));
    assertTrue(saved.triggersCalculation());
    assertEquals(rule.requiredPoints(), first.points());
    var original = Optional.of(saved.reports().get(0));
    assertTrue(rule.accept(codec.report(stream, records.get(1)), original, Optional.empty()).isEmpty());
    var next = event(codec.report(stream, records.get(2)));
    assertNotEquals(SamplingEventJsonCodec.sampleGroupId(saved), SamplingEventJsonCodec.sampleGroupId(next));

    var ref = stream.ref();
    var changed = new StreamRef(ref.spaceId(), ref.sourceInstanceId(), ref.streamId(),
        ref.streamRevision(), new Revision("3"));
    var revised = new DataStreamContract(1, changed, stream.fields());
    var modified = new RawRecord(1, raw.offset(), raw.payload().replace("1.38", "2.38"));
    for (var incoming : List.of(codec.report(stream, modified), codec.report(revised, raw))) {
      assertEquals(first.offset(), incoming.offset());
      assertEquals(SamplingEventJsonCodec.sampleGroupId(saved), SamplingEventJsonCodec.sampleGroupId(event(incoming)));
      var error = assertThrows(PointContractException.class,
          () -> rule.accept(incoming, original, Optional.empty()));
      assertEquals("REPORT_CONFLICT", error.code());
    }

    assertThrows(WireException.class, () -> codec.report(stream, records.get(3)));
    assertThrows(WireException.class, () -> codec.report(stream, records.get(4)));
  }

  @Test
  void onlySameDeviceAndTimeMayCompleteAPendingGroup() {
    var first = codec.report(stream, records.get(0));
    var inlet = new Report(first.position(), first.deviceId(), first.timestampMillis(),
        Set.of(new Identity("inlet")), first.payloadDigest());
    var waiting = event(inlet);
    var next = codec.report(stream, records.get(2));
    assertFalse(waiting.triggersCalculation());
    for (var invalid : List.of(inlet, next,
        new Report(next.position(), new Identity("D002"), next.timestampMillis(), next.points(), next.payloadDigest()),
        new Report(next.position(), next.deviceId(), next.timestampMillis() + 1, next.points(), next.payloadDigest()))) {
      assertThrows(PointContractException.class,
          () -> rule.accept(invalid, Optional.empty(), Optional.of(waiting)));
    }
    assertThrows(PointContractException.class,
        () -> rule.accept(next, Optional.empty(), Optional.of(event(first))));
  }

  @Test
  void strictEventWireRejectsScopeDriftUnknownFieldsAndNoncanonicalOffsets() {
    var event = event(codec.report(stream, records.get(0)));
    var json = codec.writeEvent(event);
    assertEquals(event, codec.readEvent(json));
    for (var invalid : List.of(
        json.replaceFirst("plant-a", "plant-b"),
        json.replace("COMPLETE_AT_TIME", "AUTO"),
        json.replace("\"100\"", "100"),
        json.replace("\"100\"", "\"0100\""),
        json.replace("\"formatVersion\":1", "\"formatVersion\":2"),
        json.replaceFirst("\\{", "{\"ownerEpoch\":1,"),
        json + json)) {
      assertThrows(WireException.class, () -> codec.readEvent(invalid));
    }
  }

  @Test
  void waitingAndTriggeredWithoutOutputAreDistinctAndCannotClaimUnconfirmedEffects() {
    var id = new Identity("test");
    var digest = PackageDigest.ofBytes(new byte[0]);
    var waiting = new SamplingReceipt(1, id, id, id, id, id, 1, 1, 2, digest, id, null, List.of());
    var empty = new SamplingReceipt(1, id, id, id, id, id, 1, 1, 2, digest, id, id, List.of());
    var json = codec.writeReceipt(waiting);
    assertEquals(waiting, codec.readReceipt(json));
    assertEquals(empty, codec.readReceipt(codec.writeReceipt(empty)));
    assertFalse(json.contains("triggerId"));
    for (var invalid : List.of(
        json.replace("[]", "[\"fake\"]"),
        json.replace("\"ownerEpoch\":\"1\"", "\"ownerEpoch\":\"0\""),
        json.replace("\"outputIds\":[]", "\"triggerId\":null"),
        json.replace("\"outputIds\":[]", "\"outputIds\":[],\"outputIds\":[]"),
        codec.writeReceipt(empty).replace("[]", "[\"same\",\"same\"]"))) {
      assertThrows(WireException.class, () -> codec.readReceipt(invalid));
    }
  }
}
