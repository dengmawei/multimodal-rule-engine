package io.gewu.platform.packages.validation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ControlledEntryValidationTest {
  @TempDir Path root;

  @Test
  void preparedMaterialCannotSkipStricterClassOrSchemaChecksByChangingProfile() throws Exception {
    byte[] bytes = fixture();
    var profile = ValidationProfile.defaults();
    var digest = PackageDigest.ofBytes(bytes);
    try (var material =
        new MaterialPreparer(profile)
            .prepare(
                new PackageMaterial("test-raw", () -> new ByteArrayInputStream(bytes), digest),
                context())) {
      var stricter =
          new ValidationProfile(
              profile.rawBytes(),
              profile.expandedBytes(),
              profile.entryBytes(),
              profile.entries(),
              profile.pathLength(),
              profile.pathDepth(),
              profile.jsonBytes(),
              1,
              profile.jars(),
              profile.schemaNodes(),
              profile.refDepth());
      var policy =
          TrustedPluginPolicy.read(
              new ByteArrayInputStream(
                  ("space-test " + digest.value())
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      var validator = new ControlledEntryValidator(stricter, policy, new ProcessSupervisor());
      Path attempt = Files.createDirectory(root.resolve("attempt"));
      var failure =
          assertThrows(
              IOException.class,
              () ->
                  validator.start(
                      new Identity("space-test"),
                      new Identity("attempt-1"),
                      material,
                      attempt,
                      Duration.ofSeconds(10),
                      context()));
      assertEquals("VALIDATION_PROFILE_MISMATCH", failure.getMessage());
      try (var files = Files.list(attempt)) {
        assertEquals(0, files.count());
      }
    }
  }

  @Test
  void realStaticMaterialFlowsThroughTrustedIsolatedEntryVerification() throws Exception {
    byte[] bytes = fixture();
    var digest = PackageDigest.ofBytes(bytes);
    var profile = ValidationProfile.defaults();
    try (var material =
        new MaterialPreparer(profile)
            .prepare(
                new PackageMaterial("test-raw", () -> new ByteArrayInputStream(bytes), digest),
                context())) {
      var policy =
          TrustedPluginPolicy.read(
              new ByteArrayInputStream(
                  ("space-test " + digest.value())
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      var validator = new ControlledEntryValidator(profile, policy, new ProcessSupervisor());
      Path attempt = Files.createDirectory(root.resolve("attempt"));
      try (var session =
          validator.start(
              new Identity("space-test"),
              new Identity("attempt-1"),
              material,
              attempt,
              Duration.ofSeconds(10),
              context())) {
        assertThrows(IOException.class, material::close);
        var result = await(session);
        assertTrue(result.successful());
        assertEquals(digest, result.result().packageDigest());
        assertEquals(2, result.result().constructedEntries());
        // Fault window: a previous cleanup removed request metadata but the remaining files/pin
        // still need release. A termination observation already obtained must remain usable.
        Files.delete(attempt.resolve("request.bin"));
      }
      assertFalse(Files.exists(attempt));
      assertTrue(
          material.staticResult().report().checks().stream()
              .anyMatch(
                  c ->
                      c.checkId().equals("controlled-load")
                          && c.status() == InstallContracts.CheckStatus.NOT_VERIFIED));
    }
    try (var files = Files.list(root)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  void uploadAndStaticPassDoNotGrantExecution() throws Exception {
    byte[] bytes = fixture();
    var profile = ValidationProfile.defaults();
    try (var material =
        new MaterialPreparer(profile)
            .prepare(
                new PackageMaterial(
                    "test-raw",
                    () -> new ByteArrayInputStream(bytes),
                    PackageDigest.ofBytes(bytes)),
                context())) {
      var validator =
          new ControlledEntryValidator(
              profile, TrustedPluginPolicy.denyAll(), new ProcessSupervisor());
      Path attempt = Files.createDirectory(root.resolve("attempt"));
      var failure =
          assertThrows(
              IOException.class,
              () ->
                  validator.start(
                      new Identity("space-test"),
                      new Identity("attempt-1"),
                      material,
                      attempt,
                      Duration.ofSeconds(10),
                      context()));
      assertEquals("PLUGIN_NOT_TRUSTED", failure.getMessage());
      try (var files = Files.list(attempt)) {
        assertEquals(0, files.count());
      }
      Files.delete(attempt);
    }
  }

  byte[] fixture() throws Exception {
    return fixture(PackageFixtures.MANIFEST);
  }

  @Test
  void isolatedVerifierChecksTheDeclaredOperationEvenWithValidPlannerAndFactory() throws Exception {
    var observed = extensions("testplugin.TrustedFactory");
    assertEquals("SPI_TYPE", observed.code());
    assertEquals(0, observed.constructedEntries());
  }

  @Test
  void isolatedVerifierConstructsBothExtensionsWithoutBusinessCalls() throws Exception {
    var observed = extensions("testplugin.TrustedExtension");
    assertEquals("ENTRY_OK", observed.code());
    assertEquals(4, observed.constructedEntries());
    assertTrue(observed.loaderClosed());
  }

  private VerificationResult extensions(String executorClass) throws Exception {
    var json = PackageFixtures.MANIFEST.replace("\"requiredCapabilities\":[]",
        "\"requiredCapabilities\":[\"PACKAGE_ASYNC_EXECUTOR_V1\",\"STRICT_ASYNC_V1\",\"CUSTOM_CODEC_V1\"]")
        .replace("\"mode\":\"java-plugin\"", """
            "mode":"java-plugin","codecs":[{"id":"state","interfaceProfile":"PUBLIC_VALUE_CODEC_V1",
            "implementationClass":"testplugin.TrustedExtension","formatVersion":"1","valueSchema":"schemas/config.schema.json"}],
            "asyncOperations":[{
            "id":"lookup","interfaceProfile":"PACKAGE_ASYNC_EXECUTOR_V1","operationRevision":"1",
            "implementationClass":"%s","effectMode":"READ_ONLY",
            "parameterSchema":"schemas/config.schema.json","resultSchema":"schemas/config.schema.json",
            "continuationSchema":"schemas/config.schema.json","requestedCapabilities":[]}]
            """.strip().formatted(executorClass));
    var bytes = fixture(json);
    var digest = PackageDigest.ofBytes(bytes);
    var profile = ValidationProfile.defaults();
    try (var material = new MaterialPreparer(profile).prepare(
        new PackageMaterial("extension", () -> new ByteArrayInputStream(bytes), digest), context())) {
      var policy = TrustedPluginPolicy.read(new ByteArrayInputStream(
          PackageFixtures.text("space-test " + digest.value())));
      var validator = new ControlledEntryValidator(profile, policy, new ProcessSupervisor());
      try (var session = validator.start(new Identity("space-test"), new Identity("attempt-extension"),
          material, Files.createDirectory(root.resolve("attempt")), Duration.ofSeconds(10), context())) {
        return await(session).result();
      }
    }
  }

  byte[] fixture(String descriptor) throws Exception {
    var content = PackageFixtures.valid();
    content.put(
        "manifest.json",
        PackageFixtures.text(
            descriptor
                .replace("example.Planner", "testplugin.TrustedPlanner")
                .replace("example.Factory", "testplugin.TrustedFactory")));
    var classes = new LinkedHashMap<String, byte[]>();
    for (Class<?> type :
        List.of(testplugin.TrustedPlanner.class, testplugin.TrustedFactory.class, testplugin.TrustedExtension.class)) {
      String name = type.getName().replace('.', '/') + ".class";
      try (var in = type.getClassLoader().getResourceAsStream(name)) {
        classes.put(name, Objects.requireNonNull(in).readAllBytes());
      }
    }
    content.put("backend/operator.jar", PackageFixtures.jar(classes));
    return PackageFixtures.zip(content);
  }

  ValidationContext context() {
    return new ValidationContext(new Identity("t04-report"), root, () -> false);
  }

  ProcessSupervisor.Observation await(ControlledEntryValidator.Session session) throws Exception {
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    do {
      var result = session.query();
      if (result.terminationProven()) return result;
      Thread.sleep(25);
    } while (System.nanoTime() < until);
    session.cancel();
    fail("child did not terminate");
    return null;
  }
}
