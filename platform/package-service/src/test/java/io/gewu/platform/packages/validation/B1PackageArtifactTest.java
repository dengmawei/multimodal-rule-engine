package io.gewu.platform.packages.validation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PackageDigest;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * Exports real T04 test classes for the later cross-process acceptance test, not an install ACK.
 */
class B1PackageArtifactTest {
  @Test
  void exportActualPackageBytesAndDigestForIndependentApplications() throws Exception {
    byte[] bytes = T05PackageFixture.valid("b1-" + UUID.randomUUID());
    Path output = Path.of("target/t05-b1-package.zip");
    Files.write(output, bytes);
    try (var archive = new ZipFile(output.toFile())) {
      assertNotNull(archive.getEntry("manifest.json"));
      assertTrue(archive.stream().anyMatch(e -> e.getName().endsWith(".jar")));
    }
    String digest = PackageDigest.ofBytes(bytes).value();
    assertEquals(digest, PackageDigest.ofBytes(Files.readAllBytes(output)).value());
    Files.writeString(Path.of("target/t05-b1-package.sha256"), digest);
  }

  @Test void exportsTheRealGraphPlanningPluginForTransportAcceptance() throws Exception {
    byte[] bytes = T05PackageFixture.graphPlanning("planning-" + UUID.randomUUID());
    Path artifact = Path.of("target/wp02-graph-planning-package.zip");
    Files.write(artifact, bytes);
    assertEquals(PackageDigest.ofBytes(bytes), PackageDigest.ofBytes(Files.readAllBytes(artifact)));
    Files.write(Path.of("target/wp03-worker-sample-package.zip"),T05PackageFixture.graphPlanning("worker-" + UUID.randomUUID(),true));
    Files.write(Path.of("target/wp05-device-statistics-package.zip"),
        T05PackageFixture.graphPlanning("statistics-" + UUID.randomUUID(),true,true));
    Files.write(Path.of("target/wp08-worker-replacement-package.zip"),
        T05PackageFixture.replacementWorker("worker-replacement-" + UUID.randomUUID()));
  }

  @Test void exportsWorkerResourceLeakFixtureForProcessAcceptance() throws Exception {
    byte[] fixture=T05PackageFixture.leakingWorker("worker-resource-leak-" + UUID.randomUUID());
    var path=Files.write(Path.of("target/wp08-worker-resource-leak-package.zip"),fixture);
    assertEquals(PackageDigest.ofBytes(fixture),PackageDigest.ofBytes(Files.readAllBytes(path)));
  }

  @Test void exportsMultipleSampleEffectsForProcessAcceptance() throws Exception {
    byte[] fixture=T05PackageFixture.multipleSampleEffects("worker-multiple-effects-1");
    var path=Files.write(Path.of("target/wp08-worker-multiple-effects-package.zip"),fixture);
    assertEquals(PackageDigest.ofBytes(fixture),PackageDigest.ofBytes(Files.readAllBytes(path)));
  }

  @Test void exportsExecutionProfileRejectionFixtures() throws Exception {
    Files.write(Path.of("target/wp08-strict-async-package.zip"),T05PackageFixture.strictAsyncGraph("strict-async-profile"));
    Files.write(Path.of("target/wp08-upsert-package.zip"),T05PackageFixture.upsertGraph("upsert-profile"));
  }

  @Test void exportsTypedTemperatureForGraphAcceptance() throws Exception {
    byte[] fixture=T05PackageFixture.typedTemperatureGraph("typed-temperature-1");
    var path=Files.write(Path.of("target/wp02-typed-temperature-package.zip"),fixture);
    assertEquals(PackageDigest.ofBytes(fixture),PackageDigest.ofBytes(Files.readAllBytes(path)));
  }

  @Test void exportsPointTemperatureEndpointsForPeriodAcceptance() throws Exception {
    byte[] bytes = T05PackageFixture.pointTemperatureEndpoints();
    var path = Files.write(Path.of("target/point-temperature-endpoints.zip"), bytes);
    assertEquals(PackageDigest.ofBytes(bytes), PackageDigest.ofBytes(Files.readAllBytes(path)));
  }

  @Test void exportsPointDeviceStatisticsForLocalMigrationAcceptance() throws Exception {
    byte[] bytes = T05PackageFixture.pointDeviceStatistics();
    var path = Files.write(Path.of("target/wp16-point-device-statistics.zip"), bytes);
    assertEquals(PackageDigest.ofBytes(bytes), PackageDigest.ofBytes(Files.readAllBytes(path)));
    try (var zip = new ZipFile(path.toFile())) {
      assertNotNull(zip.getEntry("backend/operator.jar"));
    }
  }
}
