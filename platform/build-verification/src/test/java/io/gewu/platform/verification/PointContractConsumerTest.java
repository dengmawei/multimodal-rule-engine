package io.gewu.platform.verification;

import static io.gewu.platform.verification.PointContractExamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.json.*;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** 消费方直接读取已发布 JSON，不借用生产方的建模或序列化步骤。 */
class PointContractConsumerTest {
  private static final Identity SPACE = new Identity("plant-a");
  private static final Identity GROUP = new Identity("G1");
  private static final ReadScope GRANT = new ReadScope(SPACE, Set.of(GROUP));
  // 对照运行保存的引用，不能从待读正文重新生成预期摘要。
  private static final SnapshotRef FIRST = new SnapshotRef(SPACE, GROUP, new Revision("1"),
      new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
  private static final SnapshotRef SECOND = new SnapshotRef(SPACE, GROUP, new Revision("2"),
      new PackageDigest("sha256:73267d834472d634d054a75d2a4f00cc456bd2a780fa4a11a15c0466d35a9cda"));
  private final AssetBindingSnapshotJsonCodec snapshots = new AssetBindingSnapshotJsonCodec();
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();

  @Test
  void bindsBothDriveEndsAtTheSameInstantAndSkipsOnlyUnselectedFields() throws IOException {
    var frozen = snapshots.read(example("snapshot-1.json"), FIRST, GRANT);
    assertEquals(streams.readStream(example("stream.json")), frozen.stream());
    List<Reading> readings = example("readings.jsonl").lines().map(streams::readReading).toList();
    assertEquals(List.of(10.0, 41.0, 40.0, 42.0), readings.stream()
        .map(r -> ((PublicValue.Float64Value) r.value()).value()).toList());
    assertEquals(1767225600000L, readings.get(0).timestampMillis());
    assertEquals(readings.get(0).timestampMillis(), readings.get(2).timestampMillis());
    assertNotEquals(readings.get(0).sampleId(), readings.get(2).sampleId());

    for (int i = 0; i < 2; i++) {
      var reading = readings.get(2 * i);
      var joined = frozen.resolve(reading).orElseThrow();
      var n = i + 1;
      assertEquals("D" + n, joined.reading().deviceId().value());
      assertEquals("properties.de", joined.reading().field().fieldPath());
      assertEquals("cp" + n + "de", joined.binding().acquisitionPointId().value());
      assertEquals("bp10" + n + "de", joined.binding().businessPointId().value());
      assertEquals(new Revision("1"), joined.binding().bindingRevision());
      assertEquals("P10" + n, joined.assetId().value());
      assertEquals("pump.driveTemperature", joined.templatePointId().value());
      assertEquals(FIRST, joined.snapshotRef());
      assertTrue(frozen.resolve(readings.get(2 * i + 1)).isEmpty());
    }
  }

  @Test
  void refusesIncompleteOrAmbiguousSnapshotsWithPointers() throws IOException {
    for (var change : JSON.readTree(example("invalid-snapshots.json"))) {
      var root = JSON.readTree(example("snapshot-1.json"));
      var path = change.get("path").stringValue();
      int last = path.lastIndexOf('/');
      var parent = (ObjectNode) root.at(path.substring(0, last));
      var key = path.substring(last + 1);
      assertTrue(parent.has(key));
      switch (change.get("op").stringValue()) {
        case "remove" -> parent.remove(key);
        case "replace" -> parent.set(key, change.get("value"));
        default -> fail("未识别的样例操作");
      }
      var failure = assertThrows(WireException.class, () -> snapshots.read(root.toString(), FIRST, GRANT), path);
      assertEquals(change.get("code").stringValue(), failure.diagnostic().code(), path);
      assertEquals(path, failure.diagnostic().location().jsonPointer());
    }
  }

  @Test
  void deniesBeforeMemberValidationAndNeverReturnsMemberDetails() throws IOException {
    var json = example("snapshot-1.json");
    var foreign = new ReadScope(new Identity("plant-b"), Set.of(GROUP));
    var denied = assertThrows(WireException.class, () -> snapshots.read(json, FIRST, foreign));
    assertEquals("SCOPE_DENIED", denied.diagnostic().code());
    assertEquals("", denied.diagnostic().location().jsonPointer());
    assertFalse(denied.getMessage().contains("P10"));
    for (var failure : List.of(
        assertThrows(WireException.class, () -> snapshots.read("invalid", FIRST, foreign)),
        assertThrows(WireException.class, () -> snapshots.read(json, FIRST, new ReadScope(SPACE, Set.of()))),
        assertThrows(WireException.class, () -> snapshots.read(
            json.replace("plant-a", "plant-b").replace("bp102de", "bp101de"), FIRST, GRANT)))) {
      assertEquals(denied.diagnostic(), failure.diagnostic());
    }
  }

  @Test
  void comparesTheExpandedScopeAndReopensTheExactOldVersion() throws IOException {
    var firstJson = example("snapshot-1.json");
    var secondJson = example("snapshot-2.json");
    var before = snapshots.read(firstJson, FIRST, GRANT);
    var after = snapshots.read(secondJson, SECOND, GRANT);
    var extra = Set.of(new Identity("P103"));
    assertEquals(extra, before.diff(after).added());
    assertEquals(Set.of(), before.diff(after).removed());
    assertEquals(extra, after.diff(before).removed());
    assertEquals(3, after.members().size());
    assertEquals("SNAPSHOT_MISMATCH", assertThrows(WireException.class,
        () -> snapshots.read(secondJson, FIRST, GRANT)).diagnostic().code());
    var restored = snapshots.read(firstJson, FIRST, GRANT);
    assertEquals(List.of(new Identity("P101"), new Identity("P102")), restored.members());
    assertEquals(before, restored);
    assertThrows(UnsupportedOperationException.class, () -> restored.bindings().clear());
    assertThrows(UnsupportedOperationException.class, () -> restored.members().clear());
  }

  @Test
  void rejectsAConsistentButSmallerDenominatorUnderTheSameRevision() throws IOException {
    var root = (ObjectNode) JSON.readTree(example("snapshot-1.json"));
    root.putArray("members").add("P101");
    ((ObjectNode) root.get("bindings")).remove("P102");
    var failure = assertThrows(WireException.class, () -> snapshots.read(root.toString(), FIRST, GRANT));
    assertEquals("SNAPSHOT_MISMATCH", failure.diagnostic().code());
    assertEquals("/ref/contentDigest", failure.diagnostic().location().jsonPointer());
  }

  @Test
  void driveEndFromNewDeviceRequiresTheNewBinding() throws IOException {
    var json = example("readings.jsonl").lines().findFirst().orElseThrow();
    var reading = streams.readReading(json.replace("D1", "D3").replace("\"100\"", "\"108\""));
    var before = snapshots.read(example("snapshot-1.json"), FIRST, GRANT);
    var failure = assertThrows(PointContractException.class, () -> before.resolve(reading));
    assertEquals("BINDING_MISSING", failure.code());
    assertEquals("/deviceId", failure.pointer());
    var after = snapshots.read(example("snapshot-2.json"), SECOND, GRANT);
    assertEquals("P103", after.resolve(reading).orElseThrow().assetId().value());
  }

  @Test
  void rejectsReadingsFromOtherParsersAndConflictingDeclarationsBeforeFiltering() throws IOException {
    var frozen = snapshots.read(example("snapshot-1.json"), FIRST, GRANT);
    var json = example("readings.jsonl").lines().findFirst().orElseThrow();
    for (var wrong : List.of(json.replace("plant-a", "plant-b"),
        json.replace("\"parserRevision\":\"3\"", "\"parserRevision\":\"4\""),
        json.replace("℃", "K"), json.replace("properties.de", "properties.nde"))) {
      var reading = streams.readReading(wrong);
      assertThrows(IllegalArgumentException.class, () -> frozen.resolve(reading));
    }
    assertThrows(WireException.class, () -> streams.readReading(json.replace("FLOAT64", "INT32")));
    assertThrows(WireException.class, () -> streams.readReading(json.replace("\"100\"", "100")));
  }
}
