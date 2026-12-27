package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只映射原始输入，预期来自冻结手算 CSV。Worker 探针与隔离回调使用同一份交接数据。 */
public final class Samples {
  static final Path DIR = Path.of("../../build-support/local-integration/pump-samples/v2");
  static final JsonMapper JSON = JsonMapper.builder().build();
  public static final long START = 1798336800000L;
  public static final long HOUR = 3600000L;
  public static final Identity NODE = new Identity("count");
  public static final Identity GROUP = new Identity("U01");
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{5});
  static final String TYPE = "statistics.event-count";
  static final EventRecordJsonCodec CODEC = new EventRecordJsonCodec();

  static String example() throws IOException {
    return Files.readString(Path.of("package/event-count.example.json"));
  }

  public static String twoHours(String example) {
    var config = (tools.jackson.databind.node.ObjectNode) JSON.readTree(example);
    config.put("branch", "twoHours");
    ((tools.jackson.databind.node.ObjectNode) config.get("window")).put("endMillis", Long.toString(START + 2 * HOUR));
    return new ConfigurationJsonCodec().canonicalize(config.toString()).json();
  }

  public static EventContract input() {
    var fields = new TreeMap<String, EventContract.Field>();
    for (String name : List.of("producerId", "scopeId", "groupId", "eventId", "transition"))
      fields.put(name, new EventContract.Field(STRING, true, null, null));
    for (String name : List.of("episodeId", "objectId"))
      fields.put(name, new EventContract.Field(new ValueType.NullableType(STRING), true, null, null));
    fields.put("effectiveTime", new EventContract.Field(TIMESTAMP, true, null, null));
    return new EventContract(new Identity("events"), Set.of("business-event"), fields,
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("GOOD"));
  }

  static InputContracts inputs(EventContract input) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
        new Identity("edge"), new Identity("upstream"), "out", input))));
  }

  static ResolvedNode resolve(String json, EventContract input) {
    var config = new ConfigurationJsonCodec().canonicalize(json);
    var context = new ResolveContext(NODE, new Revision("1"), Map.of(), EventCount.CAPS,
        new ResolveContext.Binding(DIGEST, TYPE, config.fingerprint()));
    return new EventCount().resolve(context, new ConfigView(config.value()), inputs(input));
  }

  static InputEvent event(String position, long millis, String eventId, String episode, String object, String action) {
    var time = new TimestampValue(Math.floorDiv(millis, 1000), Math.floorMod(millis, 1000) * 1_000_000);
    var group = new TextValue("U01");
    var payload = new ObjectValue(Map.of("groupId", group, "producerId", new TextValue("pump-alarm"),
        "scopeId", new TextValue("fleet"), "eventId", new TextValue(eventId), "episodeId", new TextValue(episode),
        "objectId", object == null ? NullValue.INSTANCE : new TextValue(object),
        "transition", new TextValue(action), "effectiveTime", time));
    var output = new OutputRecord("business-event", group, time, payload, new Quality(Set.of("GOOD"), null, List.of()),
        new RecordChange.Append());
    return new InputEvent("in", new EventRecord(new Identity(position), output, Map.of()));
  }

  static InputEvent change(InputEvent source, String field, PublicValue value) {
    var event = source.event();
    var fields = new TreeMap<>(event.payload().values());
    fields.put(field, value);
    var output = new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
        new ObjectValue(fields), event.quality(), event.change());
    return new InputEvent("in", new EventRecord(event.eventId(), output, Map.of()));
  }

  public record Sample(long at, InputEvent input) {}

  public static List<Sample> samples(String source) throws IOException {
    var assets = JSON.readTree(DIR.resolve("assets.json").toFile());
    var data = JSON.readTree(DIR.resolve("hourly-events.json").toFile());
    var start = LocalDateTime.parse(assets.get("date").asString() + "T" + data.get("start").asString())
        .atZone(ZoneId.of(assets.get("timezone").asString())).toInstant().toEpochMilli();
    assertEquals(START, start);
    assertEquals("v2", data.get("version").asString());
    var mapping = assets.get("sources").get(source);
    var result = new ArrayList<Sample>();
    for (var entry : data.get("actions")) {
      long at = start + entry.get("at").asLong() * 1000;
      if (entry.has("action")) {
        assertEquals("deadline", entry.get("action").asString());
        result.add(new Sample(at, null));
        continue;
      }
      var origin = entry.get(source);
      var fields = entry.get("fields");
      var action = switch (fields.get("change").asString()) {
        case "trigger" -> "TRIGGERED";
        case "recover" -> "RECOVERED";
        default -> throw new AssertionError(fields);
      };
      var input = event(source + "-" + mapping.get("partition").asInt() + "-" + origin.get(1).asLong(),
          start + entry.get("sample").asLong() * 1000, fields.get("event").asString(), fields.get("alarm").asString(),
          mapping.get("bindings").get(origin.get(0).asString()).asString(), action);
      CODEC.requireContract(input.event(), input());
      result.add(new Sample(at, input));
    }
    return result;
  }

  public static void compare(OutputRecord output, int from, int to) throws IOException {
    var values = output.payload().values();
    assertEquals(new TextValue("U01"), output.entityKey());
    assertEquals(new TextValue("FINAL"), values.get("phase"));
    assertEquals(new Int64Value(1), values.get("revision"));
    assertEquals(new Int64Value(START + from * 1000L), values.get("startMillis"));
    assertEquals(new Int64Value(START + to * 1000L), values.get("endMillis"));
    assertEquals(START + to * 1000L, output.eventTime().instant().toEpochMilli());
    assertEquals(Set.of("DERIVED"), output.quality().flags());
    var wanted = new HashSet<>(List.of("inputs", "unique", "triggers", "recoveries", "pumps"));
    for (var line : Files.readAllLines(Path.of("../../docs/pump-samples/v2/hourly-events.csv"))) {
      String[] row = line.split(",");
      if (!row[5].equals(from + "-" + to) || !wanted.remove(row[4])) continue;
      assertEquals(new Int64Value(Long.parseLong(row[10])), values.get(row[4]), line);
    }
    assertTrue(wanted.isEmpty());
    assertEquals(values.get("unique"), values.get("transitions"));
    assertEquals(new Int64Value(from == 0 ? 1 : 0), values.get("duplicates"));
    assertEquals(new Int64Value(0), values.get("conflicts"));
  }
}
