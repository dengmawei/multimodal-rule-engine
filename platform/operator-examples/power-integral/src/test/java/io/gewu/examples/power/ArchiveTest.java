package io.gewu.examples.power;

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
import static io.gewu.examples.power.PowerPlanner.*;
import static io.gewu.examples.power.PackageTestSupport.*;
import static io.gewu.examples.power.TestHost.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 子进程核验实际 JAR，回调重新从同一 JAR 隔离加载。独立预期用上游手算 CSV，不引用算子求值。 */
public class ArchiveTest {
  @TempDir Path temp;
  static final Path FIXTURES = Path.of("../../build-support/local-integration/pump-samples/v2");
  static final Path EXPECTED = Path.of("../../docs/pump-samples/v2");
  @Test void longValidity() throws Exception { verify(900000); }
  @Test void shortValidity() throws Exception { verify(600000); }

  @Test void powerSource() throws Exception {
    var path = assemble(true);
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    try (var zip = new ZipFile(path.toFile())) {
      var manifest = new ManifestJsonCodec().read(new String(
          zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(), UTF_8));
      var jar = zip.getInputStream(zip.getEntry("backend/operator.jar")).readAllBytes();
      var process = PlanningProcess.currentExplodedOrPlainJars();
      var config = new ConfigurationJsonCodec().canonicalize("{}");
      var context = new ResolveContext(id("source"), new Revision("1"), Map.of(), AVAILABLE);
      var request = PlanningWire.Request.discover(id("discover"), digest, manifest.operatorType(), config, context, null);
      var ports = run(process, manifest.backend(), jar, request);
      assertEquals("OK", ports.code());
      var result = run(process, manifest.backend(), jar,
          request.resolve(id("resolve"), ports.ports(), new InputContracts(Map.of())));
      assertEquals("OK", result.code());
      assertEquals(Map.of("out", input()), result.resolved().outputContracts());
    }
  }

  public interface Replay {
    void run(ResolvedNode node, OperatorFactory factory, Set<String> capabilities) throws Exception;
  }

  public void verify(int ttl) throws Exception {
    withPackage(temp, ttl, (node, factory, capabilities) -> {
      for (var source : List.of("local", "external")) replay(source, ttl, node, factory);
    });
  }

  public static void withPackage(Path temp, int ttl, Replay replay) throws Exception {
    var test = new ArchiveTest();
    test.temp = temp;
    test.load(ttl, replay);
  }

  private void load(int ttl, Replay replay) throws Exception {
    var path = assemble();
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    var resources = Map.<Identity, ResourceSnapshot>of();
    var raw = CONFIG.replace("900000", Integer.toString(ttl));
    var config = new ConfigurationJsonCodec().canonicalize(raw);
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
    var inputs = inputs(input());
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

    var original = input();
    var snapshot = new EventContract(original.contractId(), original.recordKinds(), original.fields(),
        original.keySemantics(), original.timeSemantics(),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("field"), true),
        original.qualityCodes());
    assertEquals("INPUT_EVENT_INCOMPATIBLE", run(process, backend, jar,
        request.resolve(id("snapshot"), ports.ports(), inputs(snapshot))).code());

    var admitted = PowerAdmission.verify(node, raw, inputs);
    URL file = temp.resolve("resolve/operator.jar").toUri().toURL();
    try (var loader = new PluginClassLoader(new URL[]{file})) {
      var factory = (OperatorFactory) loader.loadClass(backend.factoryClass()).getConstructor().newInstance();
      assertSame(loader, factory.getClass().getClassLoader());
      replay.run(admitted, factory, AVAILABLE);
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

  private void replay(String source, int ttl, ResolvedNode node, OperatorFactory factory) throws Exception {
    var sample = JSON.readTree(Files.readString(FIXTURES.resolve("half-hour.json")));
    var bindings = JSON.readTree(Files.readString(FIXTURES.resolve("assets.json")))
        .get("sources").get(source).get("bindings");
    boolean normal = ttl == sample.get("params").get("ttl").asInt() * 1000;
    if (!normal) assertEquals(ttl, sample.get("params").get("shortTtl").asInt() * 1000);
    var rows = Files.readAllLines(EXPECTED.resolve("half-hour.csv")).stream()
        .map(line -> line.split(",", -1)).filter(row -> row[4].startsWith(normal ? "power-" : "short-")).toList();
    assertEquals(2, rows.size());
    var details = Files.readAllLines(Path.of("verify/areas.csv")).stream()
        .map(line -> line.split(",")).filter(row -> row[0].equals(Integer.toString(ttl))).toList();
    assertEquals(3, details.size());

    var h = new TestHost(node, factory);
    int step = 0;
    for (var action : sample.get("actions")) {
      if (!action.has("sample")) continue;
      var identity = action.get(source);
      assertEquals("P101", bindings.get(identity.get(0).asString()).asString());
      long time = action.get("sample").asLong() * 1000;
      var event = sample(time, action.get("fields").get("power").asString(), action.get("id").asString(),
          source + "-" + identity.get(1).asString(), true);
      h.advance(time);
      if (time == 1800000) assertEquals(1, h.results.size());
      h.send(event);
      h.send(event);
      if (step > 0) {
        var row = details.get(step - 1);
        var actual = step < 3 ? h.current() : h.result(0);
        assertEquals(new DecimalValue(new BigDecimal(row[6]).setScale(6)), actual.values().get("area"));
        assertEquals(Long.parseLong(row[7]), integer(actual, step < 3 ? "covered" : "coveredMillis"));
      }
      if (++step == 3) {
        h.advance(1200000);
        assertTrue(h.results.isEmpty());
        h.recover();
        assertEquals(900000, integer(h.current(), "through"));
        assertEquals(900000 + ttl, integer(h.current(), "validUntil"));
      }
    }
    assertEquals(4, step);
    assertEquals(1, h.results.size());
    var result = h.result(0);
    assertEquals("s3", string(result, "sampleId"));
    assertEquals(stamp(900000), result.values().get("sampleTime"));
    assertEquals(stamp(900000 + ttl), result.values().get("validUntil"));
    assertEquals("s4", string(h.current(), "sampleId"));
    assertEquals(0, integer(h.current(), "covered"));
    for (var row : rows) {
      var field = row[4].split("-")[1];
      assertEquals(text(row[3]), h.results.get(0).entityKey());
      assertEquals(stamp(Long.parseLong(row[7]) * 1000), result.values().get("start"));
      assertEquals(stamp(Long.parseLong(row[8]) * 1000), result.values().get("end"));
      assertEquals(row[11], node.outputContracts().get("out").fields().get(field).unit());
      var expected = row[10].isEmpty() ? NullValue.INSTANCE : decimal(new BigDecimal(row[10]));
      assertEquals(expected, result.values().get(field));
      assertEquals("covered-" + integer(result, "coveredMillis") / 1000, row[13]);
    }
    assertEquals(normal ? 0 : 300000, integer(result, "missingMillis"));
    h.expect(0, normal ? "27.5" : "25", normal ? 1800000 : 1500000, normal ? null : "EXPIRED");
    System.out.println(source + "/" + ttl + " " + result);
    h.operator.close();
  }
}
