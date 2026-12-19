package io.gewu.platform.verification;

import static io.gewu.platform.verification.PointContractExamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 接入方从原始报文生产读数，资产方独立从成员清单生产快照。 */
class PointContractProducerTest {
  private static final Identity SPACE = new Identity("plant-a");
  private static final Revision ONE = new Revision("1");
  private static final DataStreamContract STREAM = new DataStreamContract(1,
      new StreamRef(SPACE, new Identity("topic-instance-7"), new Identity("pump-temperature"),
          ONE, new Revision("3")),
      List.of(new PointField("properties.de", new Identity("de"), ValueType.Primitive.FLOAT64, "℃"),
          new PointField("properties.nde", new Identity("nde"), ValueType.Primitive.FLOAT64, "℃")));
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  private static List<Reading> produce(String payload, int partition, long position) {
    return new DataStreamJsonCodec().parse(STREAM, partition, position, payload);
  }

  @Test
  void producesPublishedWireExamplesFromUnmodifiedDeviceMessages() throws IOException {
    assertEquals(JSON.readTree(example("stream.json")), JSON.readTree(codec.writeStream(STREAM)));
    var raw = original("readings.jsonl").lines().toList();
    var positions = JSON.readTree(original("scenarios.json")).get("positionByLine");
    var expected = example("readings.jsonl").lines().map(JSON::readTree).toList();

    var actual = new ArrayList<tools.jackson.databind.JsonNode>();
    for (int i = 0; i < 2; i++) {
      for (var reading : produce(raw.get(i), 0, positions.get(i).longValue())) {
        actual.add(JSON.readTree(codec.writeReading(reading)));
      }
    }
    assertEquals(expected, actual);
  }

  @Test
  void identifiesReplaysBySourcePositionAndSubItemEvenForIdenticalPayloads() throws IOException {
    var raw = original("readings.jsonl").lines().toList();
    var first = produce(raw.get(3), 0, 103);
    var de = first.get(0);
    var next = produce(raw.get(4), 0, 104).get(0);
    assertEquals(de, produce(raw.get(3), 0, 103).get(0));
    assertEquals(de.value(), next.value());
    assertNotEquals(de.sampleId(), next.sampleId());
    assertNotEquals(de.sampleId(), first.get(1).sampleId());
    assertNotEquals(de.sampleId(), produce(raw.get(3), 0, 104).get(0).sampleId());
    assertNotEquals(de.sampleId(), produce(raw.get(3), 1, 103).get(0).sampleId());
    var recreated = codec.readStream(example("stream.json").replace("topic-instance-7", "topic-instance-8"));
    assertNotEquals(de.sampleId(), codec.parse(recreated, 0, 103, raw.get(3)).get(0).sampleId());
  }

  @Test
  void rejectsBadInputAtItsDeviceFieldWithoutPublishingPartialReadings() throws IOException {
    for (var sample : JSON.readTree(example("invalid-messages.json"))) {
      var error = assertThrows(WireException.class,
          () -> produce(sample.get("payload").toString(), 0, 100));
      assertEquals(sample.get("pointer").stringValue(), error.diagnostic().location().jsonPointer());
    }
  }

  @Test
  void freezesOriginalMembersAndTheirIndependentBusinessPointsBeforeExpansion() throws IOException {
    var assets = JSON.readTree(original("assets.json"));
    var members = new ArrayList<Identity>();
    var bindings = new LinkedHashMap<Identity, Binding>();
    assets.get("pumps").properties().forEach(entry -> {
      var asset = new Identity(entry.getKey());
      members.add(asset);
      var device = entry.getValue().get("deviceId").stringValue();
      bindings.put(asset, new Binding(new Identity("cp" + device.substring(1) + "de"),
          new Identity(device), entry.getValue().get("field").stringValue(),
          new Identity("bp" + asset.value().substring(1) + "de"), ONE));
    });
    var group = new Identity(assets.get("groupId").stringValue());
    var template = new TemplatePoint(new Identity("pump.driveTemperature"),
        new Identity("de"), ValueType.Primitive.FLOAT64, "℃");
    var snapshots = new AssetBindingSnapshotJsonCodec();
    var original = snapshots.freeze(group, ONE, STREAM, template, members, bindings);

    var pump = new Identity("P103");
    members.add(pump);
    assertThrows(PointContractException.class, () -> snapshots.freeze(
        group, new Revision("2"), STREAM, template, members, bindings));
    bindings.put(pump, new Binding(new Identity("cp3de"), new Identity("D3"),
        "properties.de", new Identity("bp103de"), ONE));
    var expanded = snapshots.freeze(group, new Revision("2"), STREAM, template, members, bindings);

    assertEquals(JSON.readTree(example("snapshot-1.json")), JSON.readTree(snapshots.write(original)));
    assertEquals(JSON.readTree(example("snapshot-2.json")), JSON.readTree(snapshots.write(expanded)));
  }
}
