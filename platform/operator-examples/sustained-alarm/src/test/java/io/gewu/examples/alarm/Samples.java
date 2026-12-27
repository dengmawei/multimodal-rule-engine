package io.gewu.examples.alarm;

import io.gewu.examples.conditions.NamedCondition;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static org.junit.jupiter.api.Assertions.*;

public final class Samples {
  public static final Set<String> CONDITIONS = Set.of("PORT_DISCOVERY_V1", "STAGE_EXCHANGE_TIME_V1");
  public static final Set<String> STRICT = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE");
  public static final Set<String> TIMELY = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE");
  public static final String KIND = "group-temperature-snapshot";
  public static final Path SOURCE = Path.of("../../build-support/local-integration/pump-samples/v2/alarm-interruption.json");
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});

  public static String example() throws IOException { return Files.readString(Path.of("package/example.json")); }

  public static EventContract snapshot() {
    var fields = new TreeMap<String, EventContract.Field>();
    fields.put("groupId", new EventContract.Field(STRING, true, null, null));
    fields.put("effectiveTime", new EventContract.Field(TIMESTAMP, true, null, null));
    fields.put("meanTemperature", new EventContract.Field(new ValueType.NullableType(
        new ValueType.DecimalType(24, 6)), true, "Cel", null));
    fields.put("membersComplete", new EventContract.Field(BOOLEAN, true, null, null));
    fields.put("membersVersion", new EventContract.Field(STRING, true, null, null));
    fields.put("validUntil", new EventContract.Field(TIMESTAMP, true, null, null));
    return new EventContract(new Identity(KIND), Set.of(KIND), fields,
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(UPSERT), List.of("groupId"), true), Set.of("GOOD", "UNKNOWN"));
  }

  public static InputContracts inputs(EventContract in) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
        new Identity("edge"), new Identity("upstream"), "out", in))));
  }

  static ResolvedNode plan(OperatorPlanner planner, String json, EventContract input) {
    var config = new ConfigurationJsonCodec().canonicalize(json);
    var context = new ResolveContext(new Identity("node"), new Revision("1"), Map.of(),
        STRICT, new ResolveContext.Binding(DIGEST, "alarm.sustained", config.fingerprint()));
    return planner.resolve(context, new ConfigView(config.value()), inputs(input));
  }

  static ResolvedNode condition() throws IOException {
    return plan(new NamedCondition(), Files.readString(Path.of("../condition-routing/package/named-condition.example.json")),
        snapshot());
  }

  public static EventRecord reading(String key, long second, Integer temperature, long revision,
                                    long validUntil, String members) {
    var time = new TimestampValue(second, 0);
    var entity = new TextValue(key);
    var fields = new ObjectValue(Map.of("groupId", entity, "effectiveTime", time,
        "meanTemperature", temperature == null ? NullValue.INSTANCE : new DecimalValue(BigDecimal.valueOf(temperature).setScale(6)),
        "membersComplete", new BooleanValue(true), "membersVersion", new TextValue(members),
        "validUntil", new TimestampValue(validUntil, 0)));
    var quality = new Quality(Set.of("GOOD"), null, List.of(new Identity("source")));
    return new EventRecord(new Identity("s" + revision), new OutputRecord(KIND, entity, time, fields, quality,
        new RecordChange.Upsert(new Identity(key), new Revision(Long.toString(revision)))), Map.of());
  }

  public static InputEvent evaluate(Operator condition, EventRecord reading) {
    new EventRecordJsonCodec().requireContract(reading, snapshot());
    var results = new ArrayList<OutputRecord>();
    condition.onEvent(new InputEvent("in", reading), (port, record) -> {
      assertEquals("out", port);
      results.add(record);
    });
    assertEquals(1, results.size());
    return new InputEvent("in", new EventRecord(reading.eventId(), results.get(0), Map.of()));
  }
}
