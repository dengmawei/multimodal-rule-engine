package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class SourceCatalogJsonCodecTest {
  private final SourceCatalogJsonCodec codec = new SourceCatalogJsonCodec();
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final Source hybrid = source("kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ");
  private final Source local = source("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ");

  private static Source source(String instance) {
    return new Source(new Identity("plant-a"), new Identity(instance));
  }

  private String fixture(String path) {
    try (var in = getClass().getResourceAsStream("/source-catalog/v1/" + path)) {
      return new String(Objects.requireNonNull(in, path).readAllBytes(), StandardCharsets.UTF_8).strip();
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }

  private Page page(String name) {
    var page = codec.readPage(fixture(name + ".json"));
    assertEquals(page, codec.readPage(codec.writePage(page)));
    return page;
  }

  private List<Page> replay(String scenario) {
    var pages = new ArrayList<Page>();
    for (var name : JsonSupport.parse(fixture("hybrid/replay.json")).get(scenario))
      pages.add(page("hybrid/" + name.stringValue()));
    return pages;
  }

  private void reject(String code, List<Page> pages) {
    var failure = assertThrows(PointContractException.class, () -> SourceCatalog.assemble(hybrid, pages));
    assertEquals(code, failure.code());
  }

  @Test
  void completeAndDuplicateHaveSameSixPointsAndEmptyIsExplicit() {
    var complete = SourceCatalog.assemble(hybrid, replay("complete"));
    assertEquals(new Revision("7"), complete.version());
    assertEquals(6, complete.points().size());
    assertEquals(complete.points(), SourceCatalog.assemble(hybrid, replay("duplicate")).points());
    var empty = SourceCatalog.assemble(hybrid, replay("empty"));
    assertEquals(new Revision("8"), empty.version());
    assertTrue(empty.points().isEmpty());
    assertThrows(UnsupportedOperationException.class, () -> complete.points().clear());
  }

  @Test
  void noPartialSnapshotOnGapOrConflictingRetry() {
    var first = page("hybrid/page-1");
    reject("PAGE_GAP", List.of());
    reject("PAGE_GAP", replay("gap"));
    reject("PAGE_GAP", List.of(first, page("hybrid/page-2")));
    reject("PAGE_GAP", List.of(page("hybrid/page-2")));
    reject("SOURCE_MISMATCH", List.of(page("local/page-1")));
    reject("SNAPSHOT_CHANGED", List.of(first, page("hybrid/empty")));
    reject("PAGE_CONFLICT", List.of(first,
        codec.readPage(codec.writePage(first).replace("入口压力", "新名称"))));
    reject("DUPLICATE_POINT", List.of(first, new Page(1, hybrid, first.snapshotVersion(),
        2, 2, 6, first.items())));
  }

  @Test
  void checkVersionCountAndDeviceConsistencyAcrossPageBoundaries() {
    var first = page("hybrid/page-1");
    var second = codec.writePage(page("hybrid/page-2"));
    reject("SNAPSHOT_CHANGED", List.of(first,
        codec.readPage(second.replace("\"snapshotVersion\":\"7\"", "\"snapshotVersion\":\"9\""))));
    reject("SNAPSHOT_CHANGED", List.of(first,
        codec.readPage(second.replace("\"totalPoints\":6", "\"totalPoints\":7"))));
    reject("DEVICE_CONFLICT", List.of(first, codec.readPage(second.replace("D002", "D001"))));
    reject("DUPLICATE_FIELD", List.of(first, codec.readPage(second.replace("D002", "D001")
        .replace("外部泵 2", "外部泵 1").replace("inlet", "other"))));
  }

  @Test
  void rejectShortAndExtraPagesAndUntrustedFields() {
    var json = codec.writePage(page("hybrid/empty"));
    for (var invalid : List.of(
        json.replace("\"totalPoints\":0", "\"totalPoints\":1"),
        json.replace("\"pageNumber\":1", "\"pageNumber\":2"),
        json.replace("\"pageSize\":2", "\"pageSize\":101"),
        json.replace("\"formatVersion\":1", "\"formatVersion\":2"),
        json.replace("\"snapshotVersion\":\"8\"", "\"snapshotVersion\":8"),
        json.replace("\"items\":[]", "\"items\":[],\"businessPointId\":\"other\""),
        json.replace("\"items\":[]", "\"items\":[],\"items\":[]"),
        json.replace("\"items\":[]", "\"grant\":true"), json + "{}"))
      assertThrows(WireException.class, () -> codec.readPage(invalid));
  }

  private List<RawRecord> records(String mode) {
    var records = fixture(mode + "/records.jsonl").lines().map(codec::readRecord).toList();
    for (var record : records) assertEquals(record, codec.readRecord(codec.writeRecord(record)));
    assertEquals(fixture(mode + "/message.json"), records.get(0).payload());
    return records;
  }

  @Test
  void sameDeviceAndCodeInOneSpaceStayIsolatedEvenAtTheSameOffset() {
    var left = SourceCatalog.assemble(local, List.of(page("local/page-1"), page("local/page-2")));
    var right = SourceCatalog.assemble(hybrid, replay("complete"));
    assertEquals(4, left.points().size());
    var a = codec.parse(streams.readStream(fixture("local/stream.json")), records("local").get(0));
    var b = codec.parse(streams.readStream(fixture("hybrid/stream.json")), records("hybrid").get(0));
    assertEquals(List.of(0.40, 1.10), values(a));
    assertEquals(List.of(0.50, 1.38), values(b));
    for (int i = 0; i < 2; i++) {
      var x = left.resolve(a.get(i));
      var y = right.resolve(b.get(i));
      assertEquals(x.device().deviceId(), y.device().deviceId());
      assertEquals(x.pointCode(), y.pointCode());
      assertNotEquals(x.device(), y.device());
      assertNotEquals(x, y);
      assertNotEquals(a.get(i).sampleId(), b.get(i).sampleId());
    }
    assertThrows(PointContractException.class, () -> left.resolve(b.get(0)));
    assertThrows(PointContractException.class, () -> right.resolve(a.get(0)));
  }

  private List<Double> values(List<DataStreamContract.Reading> readings) {
    return readings.stream().map(r -> ((PublicValue.Float64Value) r.value()).value()).toList();
  }

  @Test
  void physicalIdentitySurvivesParserChangesButRemainsScoped() {
    var record = records("local").get(0);
    var stream = fixture("local/stream.json");
    var current = codec.parse(streams.readStream(stream), record).get(0);
    var changed = codec.parse(streams.readStream(
        stream.replace("\"parserRevision\": \"1\"", "\"parserRevision\": \"2\"")), record).get(0);
    assertEquals(PointKey.of(current), PointKey.of(changed));
    assertNotEquals(current.sampleId(), changed.sampleId());
    assertEquals(record.offset(), new Offset(Source.of(changed.source().stream()),
        changed.source().partition(), changed.source().position()));

    var otherSpace = new Source(new Identity("plant-b"), local.sourceInstanceId());
    assertNotEquals(record.offset(), new Offset(otherSpace, 0, 100));
    assertNotEquals(record.offset(), new Offset(local, 1, 100));
    var foreign = streams.readStream(stream.replace("plant-a", "plant-b"));
    assertThrows(WireException.class, () -> codec.parse(foreign, record));
    assertThrows(PointContractException.class, () ->
        SourceCatalog.assemble(otherSpace, List.of(page("local/page-1"), page("local/page-2"))));
  }

  @Test
  void malformedPayloadIsPreservedButUntrustedPositionsAreRejected() {
    var broken = records("local").get(3);
    assertEquals(102, broken.offset().position());
    assertTrue(broken.payload().contains("0.40"));
    var stream = streams.readStream(fixture("local/stream.json"));
    assertThrows(WireException.class, () -> codec.parse(stream, broken));

    var json = codec.writeRecord(broken);
    for (var invalid : List.of(
        json.replace("\"102\"", "102"), json.replace("\"102\"", "\"-1\""),
        json.replace("\"102\"", "\"0102\""), json.replace("\"partition\":0", "\"partition\":-1"),
        json.replace("\"formatVersion\":1", "\"formatVersion\":2")))
      assertThrows(WireException.class, () -> codec.readRecord(invalid));
  }

  @Test
  void samePositionReplaysExactlyButNextPositionAndRebuiltTopicAreNew() {
    var stream = streams.readStream(fixture("hybrid/stream.json"));
    var records = records("hybrid");
    var first = records.get(0);
    var a = codec.parse(stream, first);
    assertEquals(first, records.get(1));
    assertEquals(a, codec.parse(stream, records.get(1)));
    var next = codec.parse(stream, records.get(2));
    assertEquals(values(a), values(next));
    assertNotEquals(a.get(0).sampleId(), next.get(0).sampleId());
    assertThrows(WireException.class, () -> codec.parse(stream, records.get(3)));

    var rebuilt = records.get(4);
    assertNotEquals(first.offset(), rebuilt.offset());
    assertEquals(first.payload(), rebuilt.payload());
    assertEquals("SOURCE_MISMATCH", assertThrows(WireException.class,
        () -> codec.parse(stream, rebuilt)).diagnostic().code());
    var after = streams.readStream(fixture("hybrid/stream.json")
        .replace(hybrid.sourceInstanceId().value(), rebuilt.offset().source().sourceInstanceId().value()));
    var b = codec.parse(after, rebuilt);
    assertNotEquals(a.get(0).sampleId(), b.get(0).sampleId());
    assertNotEquals(PointKey.of(a.get(0)), PointKey.of(b.get(0)));
  }
}
