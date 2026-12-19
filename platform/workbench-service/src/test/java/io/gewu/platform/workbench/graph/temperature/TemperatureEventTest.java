package io.gewu.platform.workbench.graph.temperature;

import static io.gewu.platform.workbench.graph.temperature.TemperaturePlan.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 读入接入方样例，按发布计划中的实际三条边复核输出值和宿主信封。 */
class TemperatureEventTest {
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();

  @Test
  void routesBothPumpsWithoutLosingTheirOwnSamplesAndPublishesTheFirstMean() throws Exception {
    var draft = fixed();
    var plan = draft.compile();
    var scope = new ReadScope(new Identity("plant-a"), Set.of(new Identity("G1")));
    var snapshot = new AssetBindingSnapshotJsonCodec().read(resource("/point-contracts/v1/snapshot-1.json"),
        draft.snapshotRef(), scope);
    var readings = resource("/point-contracts/v1/readings.jsonl").lines()
        .map(new DataStreamJsonCodec()::readReading).map(snapshot::resolve).flatMap(Optional::stream).toList();
    assertEquals(2, readings.size());

    var wire = new ArrayList<String>();
    var members = new LinkedHashMap<PublicValue, PublicValue>();
    var samples = new ArrayList<EventRecord>();
    for (var reading : readings) {
      var sample = transmit(plan, "by-group", single(reading), wire);
      samples.add(sample);
      var fields = new HashMap<>(sample.payload().values());
      assertEquals(new TextValue("G1"), fields.remove("groupId"));
      assertEquals(sample.entityKey(), fields.get("assetId"));
      fields.put("sampleTime", sample.eventTime());
      assertNull(members.put(sample.entityKey(), new ObjectValue(fields)));
    }
    assertEquals(List.of(new TextValue("P101"), new TextValue("P102")), List.copyOf(members.keySet()));
    assertEquals(snapshot.members().size(), members.size());

    var group = new TextValue("G1");
    var time = new TimestampValue(1767225600, 0);
    var collection = transmit(plan, "complete", new EventRecord(new Identity("complete-101"),
        output("complete-set", group, time, Map.of("groupId", group, "members", new ListValue(List.copyOf(members.values())))),
        samples.get(1).trace()), wire);
    var decoded = ((ListValue) collection.payload().values().get("members")).values();
    assertEquals(2, decoded.size());
    double total = 0;
    for (int i = 0; i < 2; i++) {
      var item = ((ObjectValue) decoded.get(i)).values();
      assertEquals(new TextValue(i == 0 ? "P101" : "P102"), item.get("assetId"));
      assertEquals(new TextValue(i == 0 ? "bp101de" : "bp102de"), item.get("businessPointId"));
      assertEquals(new Int64Value(100 + i), item.get("position"));
      assertEquals(new TextValue("properties.de"), item.get("subItem"));
      assertEquals(time, item.get("sampleTime"));
      total += ((Float64Value) item.get("temperature")).value();
    }
    var result = transmit(plan, "publish", new EventRecord(new Identity("mean-101"),
        output("group-mean", group, time, Map.of("groupId", group, "memberCount", new Int32Value(decoded.size()),
            "mean", new Float64Value(total / decoded.size()))), collection.trace()), wire);
    assertEquals(group, result.entityKey());
    assertNotEquals(samples.get(0).trace(), samples.get(1).trace());
    assertEquals(samples.get(1).trace(), result.trace());
    assertEquals(new Float64Value(25), result.payload().values().get("mean"));
    assertThrows(WireException.class, () -> events.requireContract(result, edge(plan, "complete")));
    var folder = Files.createDirectories(Path.of("target/group-temperature-plan"));
    Files.write(folder.resolve("events.jsonl"), wire);
  }

  private static EventRecord single(BusinessReading sample) {
    var raw = sample.reading();
    var source = raw.source();
    var trigger = new Trigger(source.stream().sourceInstanceId(), source.partition(), source.position(),
        new Identity(raw.sampleId().subItem()), sample.snapshotRef().groupId());
    var time = Instant.ofEpochMilli(raw.timestampMillis());
    var asset = new TextValue(sample.assetId().value());
    var reading = output("reading", asset, new TimestampValue(time.getEpochSecond(), time.getNano()), Map.of(
        "assetId", asset, "businessPointId", new TextValue(sample.binding().businessPointId().value()),
        "groupId", new TextValue(sample.snapshotRef().groupId().value()), "temperature", raw.value(),
        "position", new Int64Value(source.position()), "partition", new Int32Value(source.partition()),
        "subItem", new TextValue(raw.sampleId().subItem())));
    return new EventRecord(new Identity("sample-" + source.position()), reading, Map.of("trigger", trigger.triggerId()));
  }

  private static OutputRecord output(String kind, TextValue key, TimestampValue time, Map<String, PublicValue> payload) {
    return new OutputRecord(kind, key, time, new ObjectValue(payload), Quality.unknown(), new RecordChange.Append());
  }

  private static EventContract edge(ExecutionPlan plan, String id) {
    return plan.exchanges().stream().map(ExecutionPlan.ExchangeSpec::edge)
        .filter(e -> e.edgeId().value().equals(id)).findFirst().orElseThrow().contract();
  }

  private EventRecord transmit(ExecutionPlan plan, String id, EventRecord source, List<String> wire) {
    var contract = edge(plan, id);
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    contract.fields().forEach((name, field) -> fields.put(name, new ValueType.FieldSpec(field.type(), field.required())));
    var type = new ValueType.ObjectType(fields);
    assertEquals(source.payload(), values.decode(values.encode(source.payload(), type), type));

    var body = events.encode(source);
    var restored = events.decode(body);
    events.requireContract(restored, contract);
    assertEquals(source, restored);
    wire.add(body);
    return restored;
  }
}
