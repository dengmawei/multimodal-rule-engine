package io.gewu.examples.metershift;

import io.gewu.examples.metershift.ReportArchiveTest.Loaded;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.PackageTestSupport.JSON;
import static io.gewu.examples.metershift.ReportArchiveTest.*;
import static io.gewu.examples.metershift.ReportHost.*;
import static org.junit.jupiter.api.Assertions.*;

/** 同一候选的精确包联验。真实宿主执行每个节点，节点间原文转交和来源授权只在此夹具内实现。 */
public final class JointReplay {
  private static final Path REPORT = Path.of("verify/gewu-interval-report-1.0.0.zip");
  private static final String REPORT_SHA = "sha256:8d12672e405b87320e2e2decd8783b1e35ac1f8f57585cbac17cfc7a517821af";
  private static final EventRecordJsonCodec RECORDS = new EventRecordJsonCodec();
  private static final Limits LIMITS = new Limits(1, 64, 500000, 2 * DAY, 4, 100, 64);
  private static final Set<String> TARGET = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP",
      "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP");

  private record Measurement(EventRecord event, long sequence, long received, List<Emission> outputs) {}

  /** 来源位置从原报取，物理设备与业务键分开。不同来源的相同业务区间应具有同一身份。 */
  private record Source(String name, int partition, long first, Identity device, Identity subject) {
    static Source bind(JsonNode sources, String name, JsonNode sample) {
      var asset = sources.get(name);
      var origin = sample.get("actions").get(0).get(name);
      String device = origin.get(0).asString();
      return new Source(name, asset.get("partition").asInt(), origin.get(1).asLong(),
          id(device), id(asset.get("bindings").get(device).asString()));
    }

    EventRecord reading(JsonNode action, boolean power) {
      var origin = action.get(name);
      assertEquals(device.value(), origin.get(0).asString());
      var fields = action.get("fields");
      String field = power ? "power" : "reading";
      var payload = new TreeMap<String, PublicValue>();
      payload.put("field", text(field));
      payload.put("sampleId", text(action.get("id").asString()));
      payload.put("measured", new BooleanValue(true));
      payload.put("value", decimal(new BigDecimal(fields.get(field).asString())));
      if (!power) {
        payload.put("generation", text(fields.get("meter").asString()));
        for (String key : List.of("previousSample", "rollovers", "oldTerminal")) payload.put(key, NullValue.INSTANCE);
      }
      long t = action.get("sample").asLong() * 1000;
      var record = output(power ? "instantReading" : "counterReading", text(subject.value()), time(t),
          object(payload), "GOOD");
      var offset = origin.get(1).asLong();
      return new EventRecord(id(name + "-" + partition + "-" + offset), record,
          Map.of("source", id(name), "device", device, "sample", id(action.get("id").asString()),
              "offset", id(Long.toString(offset)), "partition", id(Integer.toString(partition))));
    }
  }

  /** 每个交接都交给 Worker 校验。重启后同一快照和后缀在两个实例上逐步比较完整候选。 */
  private static final class Stage implements AutoCloseable {
    final ReportIngress ingress;
    final Loaded loaded;
    final ManagedTimeHost primary;
    ManagedTimeHost recovered;
    Snapshot state;
    Snapshot restarted;
    long offset;
    final List<OutputRecord> results = new ArrayList<>();

    Stage(Loaded loaded, Source source, boolean strict, long validity) {
      this.loaded = loaded;
      ingress = new ReportIngress(id(source.name()), source.partition(), source.first(), source.device(),
          source.subject(), loaded.node().nodeId(), strict, validity);
      offset = source.first();
      primary = open();
      state = primary.empty();
    }

    private ManagedTimeHost open() {
      var node = loaded.node();
      var binding = new Binding(node, loaded.factory(), loaded.resources(), Map.of("in", loaded.input()),
          ReportIngress::decode, action -> RuntimeWindow.Phase.CLOSE_INTERVAL, d -> fail(d.toString()));
      var route = new Route(ingress.branch, Mode.ORDERED, List.of(node.nodeId()), t -> { throw new AssertionError(); });
      return new ManagedTimeHost(PARTITION, LIMITS, TARGET, List.of(binding), List.of(route));
    }

    void interrupt() {
      assertNull(recovered);
      restarted = state;
      recovered = open();
    }

    Result apply(Event message, Decision expected) {
      var next = primary.apply(state, message);
      assertEquals(expected, next.decision());
      if (recovered != null) {
        var replay = recovered.apply(restarted, message);
        assertEquals(next, replay);
        restarted = replay.state();
      }
      state = next.state();
      assertEquals("MANAGED_INGRESS_ORDER", assertThrows(IllegalArgumentException.class,
          () -> primary.apply(state, message)).getMessage());
      for (var emission : next.outputs()) {
        assertEquals(loaded.node().nodeId(), emission.owner().nodeId());
        assertEquals(ingress.branch.subject(), emission.owner().key().value());
        assertEquals("out", emission.port());
        results.add(emission.value());
      }
      return next;
    }

    Event send(EventRecord record, long received, Decision expected) {
      var message = ingress.accept(record, received, offset++);
      // 篡改来源位置不能靠原始载荷相同获得第二次接管。
      var t = message.trigger();
      var wrong = new ResultDelivery.Trigger(t.sourceInstance(), t.sourcePartition(), t.offset() + 1,
          t.itemId(), t.groupId());
      var forged = new Event(message.position(), message.kind(), wrong, message.source());
      assertEquals("MANAGED_READING_MISMATCH", assertThrows(IllegalArgumentException.class,
          () -> primary.apply(state, forged)).getMessage());
      assertTrue(apply(message, expected).outputs().isEmpty());
      return message;
    }

    Measurement measure(Source source, JsonNode action, boolean power) {
      long at = action.get("at").asLong() * 1000;
      var reading = source.reading(action, power);
      assertEquals(action.get(source.name()).get(1).asLong(), offset);
      var frame = BranchTimeline.Frame.decode(send(reading, at, Decision.BUFFERED).source());
      long end = millis(reading.eventTime());
      if (!power) {
        assertTrue(apply(ingress.advance(end, at), Decision.CONTROL).outputs().isEmpty());
        assertEquals(1, state.items());
      }
      var result = apply(ingress.advance(power ? end : end + 1, at), Decision.CONTROL);
      return new Measurement(ReportIngress.decode(frame).get(0).event(), frame.takeoverSeq(),
          frame.reading().takenAtMillis(), result.outputs());
    }

    List<ObjectValue> rows(String kind) {
      return results.stream().filter(r -> kind.equals(r.recordKind())).map(OutputRecord::payload).toList();
    }

    @Override public void close() {
      if (recovered != null) recovered.close();
      primary.close();
      ingress.close();
    }
  }

  /** 旧宿主按信封发布时间排队。受控交换保留原事件原文和双端来源，显式区分发布时间和接管位置。 */
  private record Transfer(EventRecord original, long received) {
    static Transfer create(Measurement before, Measurement current, int ordinal, long order) {
      assertTrue(before.sequence() < current.sequence());
      assertTrue(before.received() <= current.received());
      var left = before.event();
      var right = current.event();
      var emission = current.outputs().get(ordinal);
      var value = emission.value();
      long publication = millis(value.eventTime());
      assertEquals(millis(right.eventTime()) + 1, publication);
      var identity = PlanningFingerprint.of("meter-report-exchange", List.of(emission.owner().nodeId(),
          emission.trigger(), emission.port(), ordinal, left.eventId(), right.eventId()));
      var trace = new TreeMap<>(right.trace());
      trace.put("left", left.eventId());
      trace.put("right", right.eventId());
      trace.put("trigger", emission.trigger());
      trace.put("publication", id(Long.toString(publication)));
      trace.put("leftSequence", id(Long.toString(before.sequence())));
      trace.put("rightSequence", id(Long.toString(current.sequence())));
      trace.put("received", id(Long.toString(current.received())));
      trace.put("order", id(Long.toString(order)));
      var record = new EventRecord(id(identity.value()), value, trace);
      RECORDS.requireContract(record, IntervalCoverageContract.contract());
      var entry = IntervalCoverageContract.read(record);
      if (entry instanceof IntervalCoverageContract.QuantityInterval interval) {
        assertEquals(0, ordinal);
        assertEquals(left.eventTime(), interval.start());
        assertEquals(right.eventTime(), interval.end());
      } else {
        assertEquals(1, ordinal);
        assertEquals(right.eventTime(), ((IntervalCoverageContract.CoverageBoundary) entry).closedThrough());
      }
      return new Transfer(record, Math.max(publication, current.received()));
    }

    EventRecord publish() {
      if (millis(original.eventTime()) == received) return original;
      var v = original.value();
      var republished = new OutputRecord(v.recordKind(), v.entityKey(), time(received), v.payload(), v.quality(), v.change());
      // 重发信封另有稳定身份，不能让同一个传输 ID 指向不同原文。原始业务区间 ID 保持不变。
      var trace = new TreeMap<>(original.trace());
      trace.put("original", original.eventId());
      var event = new EventRecord(id("republished-" + original.eventId().value()), republished, trace);
      RECORDS.requireContract(event, IntervalCoverageContract.contract());
      return event;
    }
  }

  static void shifts(String name, JsonNode sample, Source source, Loaded delta, Loaded shift, Loaded day)
      throws Exception {
    var exchange = new Source("meter", 0, 0, source.subject(), source.subject());
    try (var upstream = new Stage(delta, source, true, DAY);
         var byShift = new Stage(shift, exchange, false, DAY);
         var direct = new Stage(day, exchange, false, DAY)) {
      Measurement previous = null;
      int order = 0, late = 0;
      OutputRecord first = null;
      for (var action : sample.get("actions")) {
        assertEquals(++order, action.get("order").asInt());
        long at = action.get("at").asLong() * 1000;
        if (action.has("sample")) {
          var right = upstream.measure(source, action, false);
          var pair = right.outputs();
          assertEquals(previous == null ? 0 : 2, pair.size());
          for (int i = 0; i < pair.size(); i++) {
            var transfer = Transfer.create(previous, right, i, order);
            var event = transfer.publish();
            if (event != transfer.original()) {
              // 原样转发必须实测 LATE。保留原件，另验证按接管时刻显式再发布的受控试验。
              assertEquals("shifts-late", name);
              assertEquals(29160000, at);
              assertEquals(28800001, millis(transfer.original().eventTime()));
              byShift.send(transfer.original(), at, Decision.LATE);
              assertEquals(transfer.original().eventId(), event.trace().get("original"));
              assertEquals(transfer.original().payload(), event.payload());
              if (i == 0) System.out.println("raw=LATE publication=28800001 cutoff=29100000 received=" + at
                  + " from=" + event.trace().get("left").value() + " to=" + event.trace().get("right").value()
                  + " takeover=" + previous.sequence() + "/" + right.sequence()
                  + " trigger=" + event.trace().get("trigger").value());
              late++;
            }
            byShift.send(event, transfer.received(), Decision.BUFFERED);
            byShift.send(event, transfer.received(), Decision.BUFFERED);
            direct.send(transfer.original(), transfer.received(), Decision.BUFFERED);
            direct.send(transfer.original(), transfer.received(), Decision.BUFFERED);
          }
          previous = right;
        } else {
          assertEquals("deadline", action.get("action").asString());
          long end = action.get("end").asLong() * 1000;
          assertEquals(end + 5 * MINUTE, at);
          byShift.apply(byShift.ingress.seal(at, at), Decision.CONTROL);
          if (end == SHIFT) {
            first = byShift.results.get(0);
            assertEquals(1, byShift.state.timers());
            assertTrue(direct.results.isEmpty());
            assertTrue(direct.state.items() > 0);
            upstream.interrupt();
            byShift.interrupt();
            direct.interrupt();
          }
          if (end == DAY) direct.apply(direct.ingress.seal(at, at), Decision.CONTROL);
        }
      }
      assertEquals(name.equals("shifts-late") ? 2 : 0, late);
      assertEquals(first, byShift.results.get(0));
      assertEquals(0, byShift.state.items() + direct.state.items() + byShift.state.timers() + direct.state.timers());
      verify(name, source, byShift, direct);
    }
  }

  private static void verify(String name, Source source, Stage shift, Stage day) throws Exception {
    var periods = shift.rows("periodFinal");
    var direct = day.rows("periodFinal");
    var evidence = shift.rows("intervalEvidence");
    assertEquals(3, periods.size());
    assertEquals(1, direct.size());
    assertEquals(name.endsWith("normal") ? 0 : 1, evidence.size());
    assertEquals(name.endsWith("replacement") ? 1 : 0, day.rows("intervalEvidence").size());
    var sum = periods.stream().map(row -> amount(row, "knownQuantity")).reduce(BigDecimal.ZERO, BigDecimal::add);
    for (String line : Files.readAllLines(EXPECTED.resolve(name + ".csv")).stream().skip(1).toList()) {
      var row = line.split(",", -1);
      assertEquals(source.subject().value(), row[3]);
      BigDecimal expected = row[10].isEmpty() ? null : new BigDecimal(row[10]).setScale(6);
      switch (row[4]) {
        case "shift-confirmed", "shift-full", "day-confirmed", "day-full" -> {
          var record = row[4].startsWith("shift") ? periods.get(Integer.parseInt(row[5].substring(6)) - 1) : direct.get(0);
          assertEquals(expected, amount(record, row[4].endsWith("full") ? "totalQuantity" : "knownQuantity"), line);
          assertEquals(Long.parseLong(row[2]) * 1000, number(record, "cutoff"));
          assertEquals(Long.parseLong(row[7]) * 1000, number(record, "start"));
          assertEquals(Long.parseLong(row[8]) * 1000, number(record, "end"));
        }
        case "assigned" -> assertEquals(expected, sum);
        case "difference" -> {
          assertEquals(expected, amount(evidence.get(0), "quantity"));
          assertEquals(row[13].equals("unallocated") ? "UNALLOCATED" : "AFTER_CUTOFF", string(evidence.get(0), "category"));
          assertEquals(amount(direct.get(0), "totalQuantity"), sum.add(expected));
        }
        case "delta" -> { }
        default -> fail(line);
      }
    }
    if (name.endsWith("replacement")) {
      assertNull(amount(evidence.get(0), "quantity"));
      assertEquals("UNKNOWN", string(evidence.get(0), "category"));
      assertEquals("MISSING_TERMINAL", string(evidence.get(0), "reason"));
      assertEquals(20 * MINUTE, DAY - number(direct.get(0), "coveredMillis"));
      assertEquals(string(evidence.get(0), "intervalId"), string(day.rows("intervalEvidence").get(0), "intervalId"));
    }
    if (name.endsWith("replacement") || name.endsWith("missing")) {
      assertEquals(2, list(evidence.get(0), "periodIds").size());
      for (int i = 0; i < 2; i++) assertEquals(470 * MINUTE, number(periods.get(i), "coveredMillis"));
      assertEquals(string(evidence.get(0), "intervalId"),
          string((ObjectValue) list(periods.get(1), "gaps").get(0), "intervalId"));
    }
    if (name.endsWith("late")) {
      assertEquals(List.of(text("1970-01-01.0")), list(evidence.get(0), "periodIds"));
      assertEquals(470 * MINUTE, number(periods.get(0), "coveredMillis"));
    }
    System.out.println(name + "/" + source.name() + " " + periods.stream().map(r -> amount(r, "knownQuantity")).toList()
        + " evidence=" + evidence.stream().map(r -> string(r, "category") + "=" + amount(r, "quantity")
            + "/" + string(r, "intervalId")).toList()
        + " day=" + amount(direct.get(0), "knownQuantity") + " full=" + amount(direct.get(0), "totalQuantity"));
  }

  private static void compare(JsonNode sample, Source source, Loaded delta, Loaded power, Loaded shortPower)
      throws Exception {
    assertEquals("meter", sample.get("params").get("primary").asString());
    try (var meter = new Stage(delta, source, true, DAY);
         var integral = new Stage(power, source, true, 900000);
         var shorter = new Stage(shortPower, source, true, 600000)) {
      for (var action : sample.get("actions")) {
        if (!action.has("sample")) continue;
        var reading = meter.measure(source, action, false);
        for (var path : List.of(integral, shorter)) {
          var independent = path.measure(source, action, true);
          assertEquals(reading.event().eventId(), independent.event().eventId());
          assertEquals(reading.event().trace(), independent.event().trace());
          assertEquals(reading.event().eventTime(), independent.event().eventTime());
        }
      }
      var amounts = meter.rows("quantityInterval").stream().map(r -> amount(r, "quantity")).toList();
      assertEquals(List.of(new BigDecimal("5.000000"), new BigDecimal("15.000000"), new BigDecimal("7.500000")), amounts);
      BigDecimal ledger = amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
      assertEquals(new BigDecimal("27.500000"), ledger);
      assertEquals(1, integral.results.size());
      assertEquals(1, shorter.results.size());
      var complete = integral.rows("powerIntegral").get(0);
      var partial = shorter.rows("powerIntegral").get(0);
      assertEquals(ledger, amount(complete, "confirmed"));
      assertEquals(ledger, amount(complete, "full"));
      assertEquals(1800000, number(complete, "coveredMillis"));
      assertEquals(new BigDecimal("25.000000"), amount(partial, "confirmed"));
      assertEquals(1500000, number(partial, "coveredMillis"));
      assertEquals(300000, number(partial, "missingMillis"));
      assertNull(amount(partial, "full"));
      assertEquals("EXPIRED", string(partial, "reason"));
      var expected = Files.readAllLines(EXPECTED.resolve("half-hour.csv")).stream().map(s -> s.split(",", -1))
          .filter(row -> row[4].equals("ledger")).toList();
      assertEquals(1, expected.size());
      assertEquals("meter", expected.get(0)[13]);
      assertEquals(new BigDecimal(expected.get(0)[10]).setScale(6), ledger);
      System.out.println("half-hour/" + source.name() + " primary=" + ledger + " independent=" + amount(complete, "full")
          + " short=" + amount(partial, "confirmed") + " missing=300000 full=null");
    }
  }

  public static void main(String[] args) throws Exception {
    var probe = new ReportArchiveTest();
    probe.temp = Files.createTempDirectory(Path.of("target"), "joint-");
    var calendar = calendar(1);
    var points = List.of("M01", "P101").stream().map(key -> new MeteringScope.Point(id(key),
        MeteringScope.Direction.IMPORT, "kWh", MeteringScope.MultiplierOwner.SOURCE,
        BigDecimal.TEN, Set.of(id(key)), true, Set.of())).toList();
    probe.assets = resources(points, calendar, segment(calendar, 0, 3));
    assertEquals(REPORT_SHA, PackageDigest.ofBytes(Files.readAllBytes(REPORT)).value());
    try (var delta = probe.plan(DELTA, null); var shift = probe.plan(REPORT, View.SHIFT);
         var day = probe.plan(REPORT, View.NATURAL_DAY); var power = probe.power(900000);
         var shortPower = probe.power(600000)) {
      assertEquals(delta.node().outputContracts().get("out"), shift.input());
      assertEquals(shift.input(), day.input());
      assertEquals(power.node().outputContracts(), shortPower.node().outputContracts());
      probe.rejectPower(REPORT, power.node().outputContracts().get("out"));
      System.out.println("powerIntegral -> interval-report: INPUT_EVENT_INCOMPATIBLE");
      var sources = JSON.readTree(Files.readString(SAMPLES.resolve("assets.json"))).get("sources");
      for (String name : List.of("shifts-normal", "shifts-missing", "shifts-late", "shifts-replacement", "half-hour")) {
        var sample = JSON.readTree(Files.readString(SAMPLES.resolve(name + ".json")));
        for (var origin : List.of("local", "external")) {
          var source = Source.bind(sources, origin, sample);
          if (name.equals("half-hour")) compare(sample, source, delta, power, shortPower);
          else shifts(name, sample, source, delta, shift, day);
        }
      }
    }
  }
}
