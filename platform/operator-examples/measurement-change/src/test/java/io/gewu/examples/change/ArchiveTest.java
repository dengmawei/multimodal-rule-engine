package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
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
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.examples.change.PackageTestSupport.*;
import static io.gewu.examples.change.TestHost.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 子进程核验实际 JAR，回调重新从同一 JAR 隔离加载。独立预期用上游手算 CSV，不引用算子求值。 */
class ArchiveTest {
  @TempDir Path temp;
  static final Path FIXTURES = Path.of("../../build-support/local-integration/pump-samples/v2");
  static final Path EXPECTED = Path.of("../../docs/pump-samples/v2");
  static final Path CATALOG = Path.of("../../contract-json/src/test/resources/metering-calendar/v1/scope.json");

  @Test void exactTimeArchive() throws Exception { verify(false); }
  @Test void exactMeterArchive() throws Exception { verify(true); }

  private void verify(boolean meter) throws Exception {
    var path = assemble(meter);
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    var resources = meter ? scope("SOURCE", "10") : Map.<Identity, ResourceSnapshot>of();
    var config = new ConfigurationJsonCodec().canonicalize(meter ? METER : TIME);
    Manifest manifest;
    byte[] jar;
    try (var archive = new ZipFile(path.toFile())) {
      manifest = new ManifestJsonCodec().read(new String(
          archive.getInputStream(archive.getEntry("manifest.json")).readAllBytes(), UTF_8));
      assertEquals(Set.of(TOKEN, "PORT_DISCOVERY_V1"), manifest.providedCapabilities());
      var schema = JSON.readTree(archive.getInputStream(archive.getEntry("schemas/config.schema.json")));
      assertEquals(config.value().values().keySet(), schema.get("properties").propertyNames());
      jar = archive.getInputStream(archive.getEntry("backend/operator.jar")).readAllBytes();
    }
    var process = PlanningProcess.currentExplodedOrPlainJars();
    var backend = manifest.backend();
    var context = new ResolveContext(id("node"), new Revision("1"), resources, AVAILABLE);
    var request = PlanningWire.Request.discover(id("discover"), digest, manifest.operatorType(), config, context, null);
    var ports = run(process, backend, jar, request);
    assertEquals("OK", ports.code());
    var inputs = inputs(input(meter, meter ? "kWh" : "℃"));
    var planned = run(process, backend, jar, request.resolve(id("resolve"), ports.ports(), inputs));
    assertEquals("OK", planned.code());
    var node = planned.resolved();
    assertEquals(digest, node.packageDigest());
    assertNull(SamplingChecks.nodeMismatch(manifest, node, AVAILABLE));

    var legacy = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1", "BOUNDED_MAP_STATE_V1");
    var unsupported = PlanningWire.Request.discover(id("prepare"), digest, manifest.operatorType(), config,
        new ResolveContext(id("node"), new Revision("1"), resources, legacy), null);
    var rejected = run(process, backend, jar, unsupported.resolve(id("legacy"), ports.ports(), inputs));
    assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
    assertNull(rejected.resolved());

    var original = input(meter, meter ? "kWh" : "℃");
    var snapshot = new EventContract(original.contractId(), original.recordKinds(), original.fields(),
        original.keySemantics(), original.timeSemantics(),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("field"), true),
        original.qualityCodes());
    assertEquals("INPUT_EVENT_INCOMPATIBLE", run(process, backend, jar,
        request.resolve(id("snapshot"), ports.ports(), inputs(snapshot))).code());

    URL file = temp.resolve("resolve/operator.jar").toUri().toURL();
    try (var loader = new PluginClassLoader(new URL[]{file})) {
      assertThrows(ClassNotFoundException.class, () -> loader.loadClass(PREFIX + (meter ? "TimeChange" : "MeterDelta")));
      var factory = (OperatorFactory) loader.loadClass(backend.factoryClass()).getConstructor().newInstance();
      assertSame(loader, factory.getClass().getClassLoader());
      if (meter) {
        for (var name : List.of("half-hour", "shifts-normal", "shifts-missing", "shifts-replacement", "shifts-late"))
          for (var source : List.of("local", "external")) replay(name, source, node, factory, resources);
      } else {
        var h = new TestHost(node, factory, resources, "P101");
        h.send(0, "60");
        h.send(30000, "63");
        h.advance(30000);
        h.recover();
        h.advance(30001);
        assertEquals(2, h.results.size());
        assertEquals(decimal(new BigDecimal("6")), h.results.get(1).payload().values().get("rate"));
        h.operator.close();
      }
    }
  }

  private PlanningWire.Response run(PlanningProcess process, Manifest.Backend backend,
      byte[] jar, PlanningWire.Request request) throws Exception {
    var dir = Files.createDirectory(temp.resolve(request.attemptId().value()));
    Files.write(dir.resolve("operator.jar"), jar);
    var staged = new VerificationRequest(request.attemptId(), id("plant"), request.packageDigest(),
        process.sdkDigest(), DIGEST, backend.plannerClass(), backend.factoryClass(),
        List.of(new VerificationRequest.Jar("operator.jar", PackageDigest.ofBytes(jar), jar.length)));
    return process.run(dir, staged, request, Duration.ofSeconds(20));
  }

  private void replay(String name, String source, ResolvedNode node, OperatorFactory factory,
      Map<Identity, ResourceSnapshot> resources) throws Exception {
    var sample = JSON.readTree(Files.readString(FIXTURES.resolve(name + ".json")));
    var bindings = JSON.readTree(Files.readString(FIXTURES.resolve("assets.json")))
        .get("sources").get(source).get("bindings");
    var expected = Files.readAllLines(EXPECTED.resolve(name + ".csv")).stream()
        .map(line -> line.split(",", -1)).filter(row -> "delta".equals(row[4])).toList();
    var h = new TestHost(node, factory, resources, expected.get(0)[3]);
    for (var action : sample.get("actions")) {
      if (!action.has("sample")) continue; // 班次截止由下游处理，不能据此封闭上游端点。
      var identity = action.get(source);
      assertEquals(h.device, bindings.get(identity.get(0).asString()).asString());
      long time = action.get("sample").asLong() * 1000L;
      var fields = action.get("fields");
      var event = h.sample(time, fields.get("reading").asString(), fields.get("meter").asString(),
          null, null, null).event();
      var payload = new HashMap<>(event.payload().values());
      payload.put("sampleId", text(action.get("id").asString()));
      var item = new InputEvent("in", new EventRecord(id(source + "-" + identity.get(1).asString()),
          output("counterReading", event.entityKey(), time, payload, "GOOD"), Map.of()));
      h.send(item);
      h.advance(time);
      int count = h.results.size();
      h.send(item);
      h.recover();
      assertEquals(count, h.results.size());
      h.advance(time + 1);
      h.send(item);
    }
    var intervals = h.intervals();
    assertEquals(expected.size(), intervals.size());
    assertEquals(2 * intervals.size(), h.results.size());
    BigDecimal sum = BigDecimal.ZERO;
    var amounts = new ArrayList<String>();
    for (int i = 0; i < expected.size(); i++) {
      var row = expected.get(i);
      var actual = intervals.get(i);
      assertEquals(row[3], actual.address().device().value());
      assertEquals(Long.parseLong(row[7]) * 1000, millis(actual.start()));
      assertEquals(Long.parseLong(row[8]) * 1000, millis(actual.end()));
      assertEquals(millis(actual.end()) + 1, millis(actual.publicationTime()));
      assertEquals(row[11], actual.unit());
      if ("UNKNOWN".equals(row[12])) {
        assertNull(actual.quantity());
        assertEquals("missing-terminal", row[13]);
        amounts.add("MISSING_TERMINAL");
      } else {
        assertEquals("FINAL", row[12]);
        var amount = new BigDecimal(row[10]);
        assertEquals(amount.setScale(6), actual.quantity());
        sum = sum.add(actual.quantity());
        amounts.add(amount.stripTrailingZeros().toPlainString());
      }
    }
    h.assertAmounts(amounts.toArray(String[]::new));
    if (name.equals("half-hour")) {
      assertEquals(new BigDecimal("27.500000"), sum);
      var raw = Files.readAllLines(Path.of("verify/raw-intervals.csv"));
      assertEquals(raw.size() - 1, intervals.size());
      for (int i = 0; i < intervals.size(); i++) {
        var value = intervals.get(i);
        var boundary = (IntervalCoverageContract.CoverageBoundary) IntervalCoverageContract.read(
            new EventRecord(id("boundary"), h.results.get(2 * i + 1), Map.of()));
        assertEquals(raw.get(i + 1), String.join(",", value.address().device().value(),
            Long.toString(millis(value.start())), Long.toString(millis(value.end())),
            Long.toString(millis(boundary.closedThrough())), value.quantity().toPlainString(),
            value.unit(), value.intervalId().value()));
      }
    }
    System.out.println(name + "/" + source + " " + amounts + " confirmed=" + sum);
    h.operator.close();
  }

  @Test void exactScopeVersionPreservesSourceMultiplierAndRejectsIncompatibleBindings() throws Exception {
    var snapshot = resources(Files.readString(CATALOG));
    var node = resolve(true, METER, snapshot);
    var h = new TestHost(node, new MeterDelta.Factory(), snapshot, "M01");
    long start = 1768608000000L;
    assertThrows(IllegalArgumentException.class, () -> h.send(start - 1, "100"));
    h.send(start, "100");
    h.send(start + 1, "101");
    h.advance(start + 2);
    h.assertAmounts("1");
    assertThrows(IllegalArgumentException.class, () -> h.send(1768867200000L, "102"));
    assertThrows(IllegalArgumentException.class, () -> resolve(true, METER, Map.of()));
    for (String bad : List.of(METER.replace("plant", "elsewhere"), METER.replace("\"1\"", "\"2\""),
        METER.replace("IMPORT", "NET"), METER.replace("SOURCE", "RULE"), METER.replace("kWh", "m3")))
      assertThrows(IllegalArgumentException.class, () -> resolve(true, bad, snapshot));
    assertThrows(IllegalArgumentException.class, () ->
        new TestHost(node, new MeterDelta.Factory(), scope("SOURCE", "10"), "M01"));
  }
}
