package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.gewu.platform.verifier.*;
import java.time.Duration;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;

class CounterSourceTest {
  @TempDir Path root;

  @Test void trustedSourceContainsOnlyTheConnector() throws Exception {
    var file = PackageTestSupport.assembleSource();
    var digest = PackageDigest.ofBytes(Files.readAllBytes(file));
    var process = PlanningProcess.currentExplodedOrPlainJars();
    Manifest manifest;
    byte[] jar;
    try (var archive = new ZipFile(file.toFile())) {
      manifest = new ManifestJsonCodec().read(new String(archive.getInputStream(
          archive.getEntry("manifest.json")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
      jar = archive.getInputStream(archive.getEntry("backend/operator.jar")).readAllBytes();
    }
    Files.write(root.resolve("plugin.jar"), jar);
    var capabilities = Set.of("PORT_DISCOVERY_V1");
    var context = new ResolveContext(new Identity("source"), new Revision("1"), Map.of(), capabilities);
    var request = PlanningWire.Request.discover(new Identity("discover"), digest,
        manifest.operatorType(), new ConfigurationJsonCodec().canonicalize("{}"), context, null);
    var discovery = plan(process, digest, jar, request);
    assertEquals("OK", discovery.code(), discovery::toString);
    var result = plan(process, digest, jar, request.resolve(new Identity("resolve"), discovery.ports(),
        new InputContracts(Map.of())));
    assertEquals("OK", result.code(), result::toString);
    assertNull(SamplingChecks.nodeMismatch(manifest, result.resolved(), capabilities));
    assertEquals("devices", result.resolved().requirements().partition().keyDomain().value());
    assertEquals(Measurements.input(true, "kWh"), result.resolved().outputContracts().get("out"));
    try (var archive = new ZipFile(root.resolve("plugin.jar").toFile())) {
      assertNull(archive.getEntry("io/gewu/examples/change/MeterDelta.class"));
    }
  }

  private PlanningWire.Response plan(PlanningProcess process, PackageDigest digest, byte[] jar,
                                    PlanningWire.Request request) throws Exception {
    var staged = new VerificationRequest(request.attemptId(), new Identity("test"), digest,
        process.sdkDigest(), PackageDigest.ofBytes("wp01-entry-1".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        CounterSource.class.getName(), CounterSource.class.getName(),
        List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(jar), jar.length)));
    var stage = Files.createTempDirectory(root, "plan");
    Files.write(stage.resolve("plugin.jar"), jar);
    return process.run(stage, staged, request, Duration.ofSeconds(20));
  }
}
