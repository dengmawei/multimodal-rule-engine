package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.PackageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.validation.checks.SchemaChecker;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ValidationBoundariesTest {
  @TempDir Path temp;

  StaticValidationResult check(byte[] bytes, ValidationProfile p) {
    return new StaticPackageValidator(p)
        .validate(
            new PackageMaterial("bounded-fixture", () -> new ByteArrayInputStream(bytes), null),
            new ValidationContext(new Identity("report-boundary"), temp, () -> false));
  }

  StaticValidationResult check(Map<String, byte[]> m) throws IOException {
    return check(zip(m), ValidationProfile.defaults());
  }

  void clean() throws IOException {
    try (var s = Files.list(temp)) {
      assertEquals(0, s.count());
    }
  }

  @Test
  void localPointerAndFixedHostDictionaryReferencesAreResolvedOffline() throws Exception {
    for (String ref : List.of("common.json#/$defs/value", SchemaChecker.FIXED_STRING)) {
      var m = valid();
      m.put(
          "schemas/config.schema.json",
          text("{\"$schema\":\"" + SchemaChecker.DIALECT + "\",\"$ref\":\"" + ref + "\"}"));
      m.put(
          "schemas/common.json",
          text(
              "{\"$schema\":\""
                  + SchemaChecker.DIALECT
                  + "\",\"$defs\":{\"value\":{\"type\":\"string\",\"pattern\":\"^[a-z]+$\"}}}"));
      var r = check(m);
      assertTrue(r.staticChecksPassed(), () -> r.diagnostics().toString());
      clean();
    }
  }

  @Test
  void schemaDefaultIsAnAnnotationAndNotAppliedToMaterial() throws Exception {
    var m = valid();
    m.put(
        "schemas/config.schema.json",
        text(SCHEMA.replace("\"minimum\":0", "\"minimum\":0,\"default\":10")));
    var bytes = zip(m);
    var r = check(bytes, ValidationProfile.defaults());
    assertTrue(r.staticChecksPassed());
    assertEquals(PackageDigest.ofBytes(bytes), r.report().packageDigest());
    clean();
  }

  @Test
  void recursiveMissingFilesystemAndUnknownSchemaFeaturesAreRejected() throws Exception {
    for (String body :
        List.of(
            "\"$ref\":\"#\"",
            "\"$ref\":\"file:///etc/passwd\"",
            "\"$ref\":\"classpath:secret\"",
            "\"$ref\":\"missing.json\"",
            "\"$ref\":\"#/$defs/missing\"",
            "\"$dynamicRef\":\"#x\"",
            "\"format\":\"unknown\"",
            "\"$vocabulary\":{\"https://unknown/vocab\":true}",
            "\"type\":[\"integer\",\"integer\"]")) {
      var m = valid();
      m.put(
          "schemas/config.schema.json",
          text("{\"$schema\":\"" + SchemaChecker.DIALECT + "\"," + body + "}"));
      var r = check(m);
      assertFalse(r.staticChecksPassed(), body);
      clean();
    }
  }

  @Test
  void rawAggregateEntryCountPathAndJarBudgetsAreIndependent() throws Exception {
    byte[] b = zip(valid());
    var d = ValidationProfile.defaults();
    for (var p :
        List.of(
            new ValidationProfile(
                10,
                d.expandedBytes(),
                d.entryBytes(),
                d.entries(),
                240,
                16,
                d.jsonBytes(),
                d.classBytes(),
                64,
                10000,
                32),
            new ValidationProfile(
                d.rawBytes(),
                1500,
                1500,
                d.entries(),
                240,
                16,
                d.jsonBytes(),
                d.classBytes(),
                64,
                10000,
                32),
            new ValidationProfile(
                d.rawBytes(),
                d.expandedBytes(),
                d.entryBytes(),
                3,
                240,
                16,
                d.jsonBytes(),
                d.classBytes(),
                64,
                10000,
                32),
            new ValidationProfile(
                d.rawBytes(),
                d.expandedBytes(),
                d.entryBytes(),
                d.entries(),
                10,
                16,
                d.jsonBytes(),
                d.classBytes(),
                64,
                10000,
                32),
            new ValidationProfile(
                d.rawBytes(),
                d.expandedBytes(),
                d.entryBytes(),
                d.entries(),
                240,
                1,
                d.jsonBytes(),
                d.classBytes(),
                64,
                10000,
                32),
            new ValidationProfile(
                d.rawBytes(),
                d.expandedBytes(),
                d.entryBytes(),
                d.entries(),
                240,
                16,
                d.jsonBytes(),
                10,
                64,
                10000,
                32))) {
      assertFalse(check(b, p).staticChecksPassed());
      clean();
    }
  }

  @Test
  void cancellationDuringReadClosesSingleOpenedSourceAndNoPartialHash() throws Exception {
    var opens = new AtomicInteger();
    var closes = new AtomicInteger();
    var cancel = new AtomicBoolean();
    byte[] b = zip(valid());
    var source =
        new PackageMaterial(
            "one-open",
            () -> {
              opens.incrementAndGet();
              return new ByteArrayInputStream(b) {
                public synchronized int read(byte[] bytes, int off, int len) {
                  int n = super.read(bytes, off, Math.min(len, 16));
                  cancel.set(true);
                  return n;
                }

                public void close() {
                  closes.incrementAndGet();
                }
              };
            },
            null);
    var r =
        new StaticPackageValidator(ValidationProfile.defaults())
            .validate(source, new ValidationContext(new Identity("r1"), temp, cancel::get));
    assertNull(r.report());
    assertEquals(1, opens.get());
    assertEquals(1, closes.get());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("CANCELLED"));
    clean();
  }

  @Test
  void cancellationAfterSnapshotPreservesExactDigestButBlocksRemainingChecks() throws Exception {
    var reads = new AtomicInteger();
    byte[] b = zip(valid());
    var source =
        new PackageMaterial(
            "cancel-after-eof",
            () ->
                new ByteArrayInputStream(b) {
                  public synchronized int read(byte[] bytes, int off, int len) {
                    int n = super.read(bytes, off, len);
                    if (n < 0) reads.incrementAndGet();
                    return n;
                  }
                },
            null);
    var r =
        new StaticPackageValidator(ValidationProfile.defaults())
            .validate(
                source, new ValidationContext(new Identity("r1"), temp, () -> reads.get() > 0));
    assertEquals(PackageDigest.ofBytes(b), r.report().packageDigest());
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("CANCELLED"));
    clean();
  }

  @Test
  void missingManifestGivesOneRootFailureAndBlockedChecks() throws Exception {
    var m = valid();
    m.remove("manifest.json");
    var r = check(m);
    assertEquals(
        1, r.diagnostics().stream().filter(d -> d.severity() == Diagnostic.Severity.ERROR).count());
    assertTrue(
        r.report().checks().stream()
            .anyMatch(c -> c.checkId().equals("schema") && c.status() == CheckStatus.NOT_VERIFIED));
    clean();
  }

  @Test
  void manifestFailureRetainsExactJsonPointer() throws Exception {
    var m = valid();
    m.put("manifest.json", text(MANIFEST.replace("\"javaRelease\":17", "\"javaRelease\":\"17\"")));
    var r = check(m);
    assertTrue(
        r.diagnostics().stream()
            .anyMatch(d -> "/compatibility/javaRelease".equals(d.location().jsonPointer())));
    clean();
  }

  @Test
  void jarRestrictionsIncludeAgentMultiReleaseNestedAndBadMetadata() throws Exception {
    for (var entry :
        List.of(
            Map.entry(
                "META-INF/MANIFEST.MF",
                text("Manifest-Version: 1.0\r\nPremain-Class: example.Planner\r\n\r\n")),
            Map.entry("META-INF/versions/17/example/Other.class", clazz("example/Other", 61)),
            Map.entry("lib/nested.jar", jar(Map.of("a.txt", text("a")))),
            Map.entry("lib/native.so", new byte[] {1}),
            Map.entry("example/Bad.class", new byte[] {1, 2, 3}),
            Map.entry("example/Wrong.class", clazz("example/Other", 61)))) {
      var m = valid();
      m.put("backend/lib/bad.jar", jar(Map.of(entry.getKey(), entry.getValue())));
      assertFalse(check(m).staticChecksPassed());
      clean();
    }
  }

  @Test
  void actualExpansionBudgetIsNotBypassedByLyingCentralSize() throws Exception {
    var m = valid();
    m.put("frontend/large.txt", new byte[8192]);
    byte[] bytes = zip(m);
    // Rewrite central uncompressed size only, leaving real deflate bytes in the archive.
    byte[] needle = text("frontend/large.txt");
    for (int i = 0; i < bytes.length - 46; i++)
      if (bytes[i] == 0x50 && bytes[i + 1] == 0x4b && bytes[i + 2] == 1 && bytes[i + 3] == 2) {
        if (Arrays.equals(Arrays.copyOfRange(bytes, i + 46, i + 46 + needle.length), needle)) {
          bytes[i + 24] = 1;
          bytes[i + 25] = 0;
          bytes[i + 26] = 0;
          bytes[i + 27] = 0;
        }
      }
    var r = check(bytes, ValidationProfile.defaults().withEntryBytes(2048));
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("ENTRY_LIMIT"));
    clean();
  }

  @Test
  void reportsAndFixturesAreRealReproducibleEvidence() throws Exception {
    var m = valid();
    byte[] bytes = zip(m);
    var r = check(bytes, ValidationProfile.defaults());
    assertTrue(r.staticChecksPassed());
    var codec = new TransportJsonCodec();
    String json = codec.write(r.report());
    assertEquals(r.report(), codec.read(json, InstallReport.class));
    Path evidence = Path.of("target/t03-fixtures");
    Files.createDirectories(evidence);
    Files.write(evidence.resolve("valid-static-only.zip"), bytes);
    Files.writeString(evidence.resolve("valid-static-only-report.json"), json);
    m.put(
        "manifest.json",
        text(
            MANIFEST.replace(
                "\"requiredCapabilities\":[]", "\"requiredCapabilities\":[\"UNKNOWN\"]")));
    byte[] bad = zip(m);
    var rejected = check(bad, ValidationProfile.defaults());
    assertFalse(rejected.staticChecksPassed());
    Files.write(evidence.resolve("unknown-capability.zip"), bad);
    Files.writeString(
        evidence.resolve("unknown-capability-report.json"), codec.write(rejected.report()));
    clean();
  }
}
