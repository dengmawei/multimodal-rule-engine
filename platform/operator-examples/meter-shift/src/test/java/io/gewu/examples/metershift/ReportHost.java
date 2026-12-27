package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.PackageTestSupport.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

final class ReportHost implements ManagedCallbacks.Host, AutoCloseable {
  static Identity id(String name) { return new Identity(name); }
  static final Set<String> AVAILABLE = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", TOKEN,
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP");
  static final String METER = """
      {"field":"reading","unit":"kWh","maxGapMillis":86400000,"spaceId":"plant","scopeId":"workshop",
       "scopeVersion":"1","direction":"IMPORT","multiplierOwner":"SOURCE",
       "continuity":"DECLARED_NO_WRAP","modulus":"NONE"}
      """;
  static final AssetResourceRef REF = new AssetResourceRef(id("plant"), AssetResourceRef.Kind.PRODUCTION_CALENDAR,
      id("line"), new Revision("3"));
  static final Identity SCOPE = id("workshop");
  static final long MINUTE = 60_000, SHIFT = 480 * MINUTE, DAY = 3 * SHIFT;
  static final MeteringResourceJsonCodec CODEC = new MeteringResourceJsonCodec();
  static final ConfigurationJsonCodec CONFIG = new ConfigurationJsonCodec();
  static final TextValue KEY = text("M01");
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  static final Partition PARTITION = new Partition(id("plant"), id("run"), id("v1"), id("stage"), id("p0"));
  final List<OutputRecord> results = new ArrayList<>();
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();
  private final OperatorFactory factory;
  private final ResolvedNode node;
  private final Map<Identity, ResourceSnapshot> resources;
  private ManagedCallbacks callbacks;
  private Operator operator;
  ManagedFrame frame;

  static String config(View view, long delay) {
    return """
        {"field":"reading","unit":"kWh","spaceId":"plant","scopeId":"workshop","scopeVersion":"1",
         "direction":"IMPORT","calendarId":"line","calendarVersion":"3","policy":"TIMELY",
         "view":"%s","delayMillis":%d}
        """.formatted(view, delay);
  }

  static ProductionCalendar calendar(int count) {
    var days = new ArrayList<Day>();
    for (int d = 0; d < count; d++) {
      var shifts = new ArrayList<Shift>();
      for (int i = 0; i < 3; i++) {
        long at = d * DAY + i * SHIFT;
        shifts.add(new Shift(id("s" + i), "班" + i, Kind.SHIFT, at, at + SHIFT));
      }
      days.add(new Day(LocalDate.ofEpochDay(d), false, shifts));
    }
    return new ProductionCalendar(REF, "UTC", LocalTime.MIDNIGHT, days, List.of(new Maintenance(MINUTE, 2 * MINUTE)));
  }

  static CalendarSegment segment(ProductionCalendar calendar, int from, int to) {
    return CalendarSegment.of(REF, id("segment-" + from),
        new FixedCalendar(calendar.zoneId(), calendar.periods().subList(from, to)));
  }

  // 按资源格式读入超出配置文件大小的年度正文，不能把资产塞进节点配置。
  private static PublicValue value(JsonNode raw) {
    if (raw.isObject()) {
      var fields = new TreeMap<String, PublicValue>();
      raw.properties().forEach(e -> fields.put(e.getKey(), value(e.getValue())));
      return object(fields);
    }
    if (raw.isArray()) {
      var items = new ArrayList<PublicValue>();
      raw.forEach(item -> items.add(value(item)));
      return new ListValue(items);
    }
    if (raw.isBoolean()) return new BooleanValue(raw.asBoolean());
    if (raw.isNumber()) return new DecimalValue(raw.decimalValue());
    return text(raw.asString());
  }

  static Map<Identity, ResourceSnapshot> resources(ProductionCalendar calendar, CalendarSegment... parts) {
    var point = new MeteringScope.Point(id("M01"), MeteringScope.Direction.IMPORT, "kWh",
        MeteringScope.MultiplierOwner.SOURCE, BigDecimal.TEN, Set.of(id("plant")), true, Set.of());
    return resources(List.of(point), calendar, parts);
  }

  static Map<Identity, ResourceSnapshot> resources(List<MeteringScope.Point> points, ProductionCalendar calendar,
                                                    CalendarSegment... parts) {
    var ref = new AssetResourceRef(id("plant"), AssetResourceRef.Kind.METERING_SCOPE, SCOPE, new Revision("1"));
    var body = CODEC.writeScope(new MeteringScope(ref, 0, 2_000_000_000_000L, points));
    var scope = new ResourceSnapshot(SCOPE, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        PackageDigest.ofBytes(body.getBytes(UTF_8)), CONFIG.canonicalize(body).value(), Set.of("read"));

    String document = "{\"published\":" + CODEC.writeCalendar(calendar) + ",\"segments\":[" +
        String.join(",", Arrays.stream(parts).map(CODEC::writeSegment).toList()) + "]}";
    var source = new ResourceSnapshot(REF.resourceId(), ResourceSnapshot.Kind.CALENDAR,
        PackageDigest.ofBytes(document.getBytes(UTF_8)), (ObjectValue) value(JSON.readTree(document)), Set.of("readCalendar"));
    return Map.of(REF.resourceId(), source, SCOPE, scope);
  }

  static Map<Identity, ResourceSnapshot> standard() {
    var day = calendar(1);
    return resources(day, segment(day, 0, 3));
  }

  static InputContracts inputs(EventContract input) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(id("edge"), id("source"), "out", input))));
  }

  static ResolvedNode resolve(String json, Map<Identity, ResourceSnapshot> resources) {
    var config = CONFIG.canonicalize(json);
    var context = new ResolveContext(id("report"), new Revision("1"), resources, AVAILABLE,
        new ResolveContext.Binding(DIGEST, "gewu.industrial.interval-report", config.fingerprint()));
    return new ReportPlanner().resolve(context, new ConfigView(config.value()), inputs(IntervalCoverageContract.contract()));
  }

  ReportHost(View view, long delay, Map<Identity, ResourceSnapshot> resources) {
    this(resolve(config(view, delay), resources), new IntervalReport.Factory(), resources);
  }

  ReportHost(ResolvedNode node, OperatorFactory factory, Map<Identity, ResourceSnapshot> resources) {
    this.node = node;
    this.factory = factory;
    this.resources = resources;
    recover();
    frame = callbacks.empty(new BusinessKey(id("devices"), id("M01")));
  }

  void recover() {
    if (operator != null) close();
    if (frame != null) {
      var states = new HashMap<ManagedFrame.Cell, PublicValue>();
      frame.states().forEach((cell, value) -> states.put(cell, codec.decodeTagged(codec.encodeTagged(value))));
      var timers = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
      frame.timers().forEach((slot, registration) -> timers.put(slot,
          new ManagedFrame.Registration(registration.action(), codec.decodeTagged(codec.encodeTagged(registration.payload())))));
      frame = new ManagedFrame(frame.owner(), states, timers, frame.lastGeneration());
    }
    callbacks = new ManagedCallbacks(PARTITION, node, AVAILABLE, resources, this);
    operator = factory.create(node, callbacks.context());
    operator.open();
  }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    String encoded = schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema);
    return encoded.getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long eventMillis, Identity branch) { throw new AssertionError(); }
  @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.toString()); }
  @Override public void close() { operator.close(); }

  private void collect(String port, OutputRecord output) {
    assertEquals("out", port);
    new EventRecordJsonCodec().requireContract(new EventRecord(id("out"), output, Map.of()), node.outputContracts().get(port));
    results.add(output);
  }

  void send(OutputRecord record, long observed) {
    var input = new InputEvent("in", new EventRecord(id("sample"), record, Map.of()));
    frame = callbacks.onEvent(frame, new ManagedCallbacks.Observation(observed, null, null), operator, input, this::collect);
  }

  void fire(long clock) {
    if (frame.timers().isEmpty()) return;
    var action = frame.timers().values().iterator().next().action();
    frame = callbacks.onTimer(frame, new ManagedCallbacks.Observation(clock, null, clock),
        (TimerAwareV2) operator, action, this::collect);
  }

  List<ObjectValue> rows(String kind) {
    return results.stream().filter(r -> kind.equals(r.recordKind())).map(OutputRecord::payload).toList();
  }
}
