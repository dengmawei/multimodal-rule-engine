package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.PackageTestSupport.*;
import static io.gewu.examples.metershift.ReportHost.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 从精确表计差值包产生原段，隔离调用同一报告包的两个节点，另读业务手算表逐项对照。 */
class ReportArchiveTest {
  @TempDir Path temp;
  static final Path DELTA = Path.of("../measurement-change/verify/gewu-meter-delta-1.0.0.zip");
  static final Path POWER = Path.of("../power-integral/verify/gewu-power-integral-1.0.0.zip");
  static final Path SAMPLES = Path.of("../../build-support/local-integration/pump-samples/v2");
  static final Path EXPECTED = Path.of("../../docs/pump-samples/v2");
  Map<Identity, ResourceSnapshot> assets = standard();
  private final PlanningProcess process;

  ReportArchiveTest() throws java.io.IOException {
    process = PlanningProcess.currentExplodedOrPlainJars();
  }

  private PlanningWire.Response run(Manifest.Backend backend, byte[] jar, PlanningWire.Request request) throws Exception {
    var dir = Files.createDirectory(temp.resolve(request.attemptId().value()));
    Files.write(dir.resolve("operator.jar"), jar);
    var staged = new VerificationRequest(request.attemptId(), id("plant"), request.packageDigest(),
        process.sdkDigest(), DIGEST, backend.plannerClass(), backend.factoryClass(),
        List.of(new VerificationRequest.Jar("operator.jar", PackageDigest.ofBytes(jar), jar.length)));
    return process.run(dir, staged, request, Duration.ofSeconds(30));
  }

  record Loaded(PluginClassLoader loader, ResolvedNode node, OperatorFactory factory, EventContract input,
                Map<Identity, ResourceSnapshot> resources) implements AutoCloseable {
    ReportHost open() { return new ReportHost(node, factory, resources); }
    @Override public void close() throws Exception { loader.close(); }
  }

  Loaded plan(Path path, View view) throws Exception {
    return plan(path, view, 0);
  }

  Loaded power(int ttl) throws Exception {
    return plan(POWER, null, ttl);
  }

  private Loaded plan(Path path, View view, int ttl) throws Exception {
    boolean power = path.equals(POWER);
    boolean meter = !power && view == null;
    String name = power ? "power-" + ttl : meter ? "delta" : view.name();
    Map<Identity, ResourceSnapshot> resources = power ? Map.of() : meter ? Map.of(SCOPE, assets.get(SCOPE)) : assets;
    String integral = """
        {"direction":"IMPORT","field":"power","offsetMillis":0,"periodMillis":1800000,"validForMillis":%d}
        """.formatted(ttl);
    var config = CONFIG.canonicalize(power ? integral : meter ? METER : config(view, 5 * MINUTE));
    var available = power ? Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE") : AVAILABLE;
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    if (meter) assertEquals("sha256:1f242461c7d93dbdbbdbcf945e6ab5ba99fa2250315f901aaa70f85b7ab06f27", digest.value());
    if (power) assertEquals("sha256:e42a1e8bdf24e1c5086a1aa5bdbc46b7eb8541f52c23b524b75edf49e05824d1", digest.value());
    Manifest manifest;
    byte[] jar;
    try (var zip = new ZipFile(path.toFile())) {
      manifest = new ManifestJsonCodec().read(new String(zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(), UTF_8));
      if (view != null) assertEquals(Set.of(TOKEN, "PORT_DISCOVERY_V1"), manifest.providedCapabilities());
      var schema = JSON.readTree(zip.getInputStream(zip.getEntry("schemas/config.schema.json")));
      assertEquals(config.value().values().keySet(), schema.get("properties").propertyNames());
      jar = zip.getInputStream(zip.getEntry("backend/operator.jar")).readAllBytes();
    }
    var context = new ResolveContext(id(name), new Revision("1"), resources, available);
    var request = PlanningWire.Request.discover(id(name + "-discover"), digest, manifest.operatorType(), config, context, null);
    var ports = run(manifest.backend(), jar, request);
    assertEquals("OK", ports.code());
    URL file = temp.resolve(name + "-discover/operator.jar").toUri().toURL();
    var loader = new PluginClassLoader(new URL[]{file});
    EventContract contract = IntervalCoverageContract.contract();
    if (meter) contract = (EventContract) loader.loadClass("io.gewu.examples.change.Measurements")
        .getMethod("input", boolean.class, String.class).invoke(null, true, "kWh");
    if (power) contract = (EventContract) loader.loadClass("io.gewu.examples.power.PowerPlanner")
        .getMethod("input").invoke(null);
    var inbound = view == null ? inputs(contract) : reportInput(context.nodeId(), contract);
    var planned = run(manifest.backend(), jar, request.resolve(id(name + "-resolve"), ports.ports(), inbound));
    assertEquals("OK", planned.code());
    var node = planned.resolved();
    assertEquals(digest, node.packageDigest());
    assertNull(SamplingChecks.nodeMismatch(manifest, node, available));
    if (meter) assertEquals(IntervalCoverageContract.contract(), node.outputContracts().get("out"));
    if (view == View.SHIFT) {
      var legacy = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "RUNTIME_CLOCK_TIMER_V1", "BOUNDED_MAP_STATE_V1");
      var unsupported = PlanningWire.Request.discover(id("prepare"), digest, manifest.operatorType(), config,
          new ResolveContext(id(name), new Revision("1"), resources, legacy), null);
      var rejected = run(manifest.backend(), jar, unsupported.resolve(id("legacy"), ports.ports(), inputs(contract)));
      assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
      assertNull(rejected.resolved());
      assertThrows(ClassNotFoundException.class, () -> loader.loadClass(PREFIX + "IntervalAggregate"));
    }
    var factory = (OperatorFactory) loader.loadClass(manifest.backend().factoryClass()).getConstructor().newInstance();
    assertSame(loader, factory.getClass().getClassLoader());
    return new Loaded(loader, node, factory, contract, resources);
  }

  static InputContracts reportInput(Identity report, EventContract contract) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
        id("delta-" + report.value()), id("delta"), "out", contract))));
  }

  /** 按积分精确包实际输出尝试解析班报入口，证明不能通过改名将周期终值追加成原始量。 */
  void rejectPower(Path report, EventContract integral) throws Exception {
    var digest = PackageDigest.ofBytes(Files.readAllBytes(report));
    try (var zip = new ZipFile(report.toFile())) {
      var manifest = new ManifestJsonCodec().read(new String(
          zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(), UTF_8));
      var jar = zip.getInputStream(zip.getEntry("backend/operator.jar")).readAllBytes();
      var context = new ResolveContext(id("SHIFT"), new Revision("1"), assets, AVAILABLE);
      var request = PlanningWire.Request.discover(id("power-edge"), digest, manifest.operatorType(),
          CONFIG.canonicalize(config(View.SHIFT, 5 * MINUTE)), context, null);
      var ports = run(manifest.backend(), jar, request);
      assertEquals("OK", ports.code());
      var response = run(manifest.backend(), jar, request.resolve(id("reject"), ports.ports(), inputs(integral)));
      assertEquals("INPUT_EVENT_INCOMPATIBLE", response.code());
      assertNull(response.resolved());
    }
  }

  @Test void exactPackagesAndIndependentViews() throws Exception {
    var path = assemble();
    try (var delta = plan(DELTA, null); var shift = plan(path, View.SHIFT); var day = plan(path, View.NATURAL_DAY)) {
      for (String name : List.of("shifts-normal", "shifts-missing", "shifts-replacement", "shifts-late"))
        replay(name, delta.open(), shift.open(), day.open());
    }
  }

  private void replay(String name, ReportHost delta, ReportHost shift, ReportHost day) throws Exception {
    try (delta; shift; day) {
      var sample = JSON.readTree(Files.readString(SAMPLES.resolve(name + ".json")));
      for (var action : sample.get("actions")) {
        long at = action.get("at").asLong() * 1000;
        if (action.has("sample")) {
          long t = action.get("sample").asLong() * 1000;
          var fields = action.get("fields");
          var reading = output("counterReading", KEY, time(t), object(Map.of(
              "field", text("reading"), "measured", new BooleanValue(true), "sampleId", text(action.get("id").asString()),
              "generation", text(fields.get("meter").asString()), "value", decimal(fields.get("reading").decimalValue()),
              "previousSample", NullValue.INSTANCE, "rollovers", NullValue.INSTANCE, "oldTerminal", NullValue.INSTANCE)), "GOOD");
          delta.send(reading, at);
          delta.recover();
          delta.fire(t + 1);
          for (var record : delta.results) {
            for (var branch : List.of(shift, day)) {
              branch.send(record, at);
              branch.recover();
              branch.send(record, at);
            }
          }
          delta.results.clear();
        } else {
          shift.fire(at);
          day.fire(at);
          shift.recover();
          day.recover();
        }
      }

      var periods = shift.rows("periodFinal");
      var direct = day.rows("periodFinal");
      var evidence = shift.rows("intervalEvidence");
      assertEquals(3, periods.size());
      assertEquals(1, direct.size());
      assertEquals(name.endsWith("normal") ? 0 : 1, evidence.size());
      var sum = periods.stream().map(row -> amount(row, "knownQuantity")).reduce(BigDecimal.ZERO, BigDecimal::add);
      var expectedRows = Files.readAllLines(EXPECTED.resolve(name + ".csv"));
      for (String line : expectedRows.subList(1, expectedRows.size())) {
        var row = line.split(",", -1);
        var expected = row[10].isEmpty() ? null : new BigDecimal(row[10]).setScale(6);
        switch (row[4]) {
          case "shift-confirmed", "shift-full", "day-confirmed", "day-full" -> {
            var actual = row[4].startsWith("shift") ? periods.get(Integer.parseInt(row[5].substring(6)) - 1) : direct.get(0);
            assertEquals(Long.parseLong(row[2]) * 1000, number(actual, "cutoff"));
            assertEquals(Long.parseLong(row[7]) * 1000, number(actual, "start"));
            assertEquals(Long.parseLong(row[8]) * 1000, number(actual, "end"));
            assertEquals(expected, amount(actual, row[4].endsWith("full") ? "totalQuantity" : "knownQuantity"), line);
          }
          case "assigned" -> assertEquals(expected, sum);
          case "difference" -> {
            assertEquals(row[13].equals("unallocated") ? "UNALLOCATED" : "AFTER_CUTOFF", string(evidence.get(0), "category"));
            assertEquals(expected, amount(evidence.get(0), "quantity"));
            assertEquals(amount(direct.get(0), "totalQuantity"), sum.add(expected));
          }
          case "delta" -> { }
          default -> fail(line);
        }
      }
      if (name.endsWith("replacement")) {
        assertEquals("MISSING_TERMINAL", string(evidence.get(0), "reason"));
        assertEquals("UNKNOWN", string(evidence.get(0), "category"));
        assertNull(amount(evidence.get(0), "quantity"));
        assertEquals(20 * MINUTE, DAY - number(direct.get(0), "coveredMillis"));
      }
      if (name.endsWith("missing")) {
        assertEquals(2, list(evidence.get(0), "periodIds").size());
        for (int i = 0; i < 2; i++) assertEquals(470 * MINUTE, number(periods.get(i), "coveredMillis"));
        assertTrue(day.rows("intervalEvidence").isEmpty());
      }
      System.out.println(name + " shifts=" + periods.stream().map(p -> amount(p, "knownQuantity")).toList()
          + " evidence=" + evidence.stream().map(e -> string(e, "category") + "=" + amount(e, "quantity")).toList()
          + " day=" + amount(direct.get(0), "knownQuantity") + " full=" + amount(direct.get(0), "totalQuantity"));
    }
  }
}
