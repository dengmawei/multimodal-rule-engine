package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.PackageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class StaticPackageValidatorTest {
  @TempDir Path temp;

  StaticValidationResult validate(byte[] bytes) {
    return validate(bytes, null, ValidationProfile.defaults(), () -> false);
  }

  StaticValidationResult validate(
      byte[] bytes,
      PackageDigest digest,
      ValidationProfile p,
      java.util.function.BooleanSupplier cancel) {
    return new StaticPackageValidator(p)
        .validate(
            new PackageMaterial("local-fixture", () -> new ByteArrayInputStream(bytes), digest),
            new ValidationContext(new Identity("report-test"), temp, cancel));
  }

  static Set<String> codes(StaticValidationResult r) {
    return r.diagnostics().stream().map(Diagnostic::code).collect(Collectors.toSet());
  }

  void clean() throws IOException {
    try (var s = Files.list(temp)) {
      assertEquals(0, s.count());
    }
  }

  @Test
  void realPackageHasExactDigestAndExplicitDeferredChecks() throws Exception {
    var bytes = zip(valid());
    var r = validate(bytes);
    assertTrue(r.staticChecksPassed(), () -> r.diagnostics().toString());
    assertEquals(PackageDigest.ofBytes(bytes), r.report().packageDigest());
    assertTrue(
        r.report().checks().stream()
            .anyMatch(
                c ->
                    c.checkId().equals("java.spi-closure")
                        && c.status() == CheckStatus.NOT_VERIFIED));
    assertNull(System.getProperty("gewu.t03.plugin.executed"));
    assertEquals(2, r.classFacts().size());
    clean();
  }

  @Test
  void digestMismatchStopsDependentChecks() throws Exception {
    var r =
        validate(
            zip(valid()),
            PackageDigest.ofBytes(text("other")),
            ValidationProfile.defaults(),
            () -> false);
    assertTrue(codes(r).contains("DIGEST_MISMATCH"));
    assertFalse(r.staticChecksPassed());
    clean();
  }

  @TestFactory
  Stream<DynamicTest> malformedPackages() {
    Map<String, java.util.function.Consumer<LinkedHashMap<String, byte[]>>> cases =
        new LinkedHashMap<>();
    cases.put("missing-manifest", m -> m.remove("manifest.json"));
    cases.put("missing-page", m -> m.remove("frontend/index.html"));
    cases.put(
        "wrong-type",
        m -> m.put("definition.json", text("{\"operatorType\":\"example.other.type\"}")));
    cases.put(
        "unknown-required",
        m ->
            m.put(
                "manifest.json",
                text(
                    MANIFEST.replace(
                        "\"requiredCapabilities\":[]", "\"requiredCapabilities\":[\"UNKNOWN\"]"))));
    cases.put(
        "unknown-field",
        m ->
            m.put(
                "manifest.json",
                text(MANIFEST.replace("\"packageId\":", "\"unsafe\":true,\"packageId\":"))));
    cases.put(
        "network-ref",
        m ->
            m.put(
                "schemas/config.schema.json",
                text(
                    SCHEMA.replace(
                        "\"type\":\"object\"", "\"$ref\":\"https://invalid.example/schema\""))));
    cases.put(
        "outside-ref",
        m ->
            m.put(
                "schemas/config.schema.json",
                text(SCHEMA.replace("\"type\":\"object\"", "\"$ref\":\"../../secret.json\""))));
    cases.put(
        "schema-keyword",
        m ->
            m.put(
                "schemas/config.schema.json",
                text(SCHEMA.replace("\"type\":\"object\"", "\"unknownSemantic\":true"))));
    cases.put(
        "schema-shape",
        m ->
            m.put(
                "schemas/config.schema.json",
                text(SCHEMA.replace("\"minimum\":0", "\"minimum\":\"zero\""))));
    cases.put(
        "unsafe-regex",
        m ->
            m.put(
                "schemas/config.schema.json",
                text(SCHEMA.replace("\"type\":\"object\"", "\"pattern\":\"(a+)+$\""))));
    cases.put(
        "fat-jar",
        m -> {
          try {
            m.put("backend/operator.jar", jar(Map.of("BOOT-INF/classes/x.class", clazz("x", 61))));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
    cases.put(
        "new-bytecode",
        m -> {
          try {
            m.put(
                "backend/operator.jar",
                jar(Map.of("example/Planner.class", clazz("example/Planner", 65))));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
    cases.put(
        "sdk-copy",
        m -> {
          try {
            m.put(
                "backend/lib/sdk.jar",
                jar(
                    Map.of(
                        "io/gewu/platform/contracts/Identity.class",
                        clazz("io/gewu/platform/contracts/Identity", 61))));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
    cases.put(
        "duplicate-class",
        m -> {
          try {
            m.put(
                "backend/lib/copy.jar",
                jar(Map.of("example/Factory.class", clazz("example/Factory", 61))));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
    cases.put(
        "missing-entry-class",
        m -> m.put("manifest.json", text(MANIFEST.replace("example.Factory", "example.Absent"))));
    cases.put("native", m -> m.put("backend/lib/x.dll", new byte[] {1}));
    for (String path :
        List.of(
            "../escape",
            "/absolute",
            "C:/drive",
            "\\\\server\\share",
            "frontend\\a.js",
            "frontend/../a",
            "frontend/CON.txt",
            "frontend/AUX",
            "frontend/a.",
            "frontend/a:b",
            "frontend/%2e%2e/x")) cases.put("path-" + path, m -> m.put(path, text("bad")));
    cases.put("case-collision", m -> m.put("FRONTEND/INDEX.HTML", text("bad")));
    cases.put("file-directory", m -> m.put("frontend", text("bad")));
    return cases.entrySet().stream()
        .map(
            e ->
                DynamicTest.dynamicTest(
                    e.getKey(),
                    () -> {
                      var m = valid();
                      e.getValue().accept(m);
                      var r = validate(zip(m));
                      assertFalse(r.staticChecksPassed(), () -> r.toString());
                      assertFalse(codes(r).isEmpty());
                      clean();
                    }));
  }

  @Test
  void duplicateAndSymlinkEntriesRejected() throws Exception {
    var entries = new ArrayList<>(valid().entrySet());
    entries.add(entries.get(0));
    assertFalse(validate(zipEntries(entries, null)).staticChecksPassed());
    assertFalse(
        validate(zipEntries(new ArrayList<>(valid().entrySet()), "frontend/index.html"))
            .staticChecksPassed());
    clean();
  }

  @Test
  void truncatedCorruptAndOversizedContentRejected() throws Exception {
    byte[] b = zip(valid());
    assertFalse(validate(Arrays.copyOf(b, b.length - 12)).staticChecksPassed());
    b[40] ^= 127;
    assertFalse(validate(b).staticChecksPassed());
    var m = valid();
    m.put("frontend/large.txt", new byte[4096]);
    assertFalse(
        validate(zip(m), null, ValidationProfile.defaults().withEntryBytes(2048), () -> false)
            .staticChecksPassed());
    clean();
  }

  @Test
  void incompleteReadAndCancellationHaveNoInventedDigestAndCloseStream() throws Exception {
    var closed = new AtomicBoolean();
    var source =
        new PackageMaterial(
            "faulty-source",
            () ->
                new InputStream() {
                  public int read() throws IOException {
                    throw new IOException("failure");
                  }

                  public void close() {
                    closed.set(true);
                  }
                },
            null);
    var r =
        new StaticPackageValidator(ValidationProfile.defaults())
            .validate(
                source, new ValidationContext(new Identity("report-test"), temp, () -> false));
    assertNull(r.report());
    assertTrue(closed.get());
    assertFalse(r.staticChecksPassed());
    clean();
    r = validate(zip(valid()), null, ValidationProfile.defaults(), () -> true);
    assertNull(r.report());
    assertTrue(codes(r).contains("CANCELLED"));
    clean();
  }

  @Test
  void optionalFallbackAndDeferredRequiredDoNotClaimSupport() throws Exception {
    var m = valid();
    m.put(
        "manifest.json",
        text(
            MANIFEST.replace(
                "\"requiredCapabilities\":[]",
                "\"requiredCapabilities\":[\"KEYED_STATE_V1\"],\"optionalCapabilities\":{\"unknown.help\":\"OMIT_FEATURE\"}")));
    var r = validate(zip(m));
    assertTrue(r.staticChecksPassed(), () -> r.diagnostics().toString());
    assertTrue(codes(r).contains("CAPABILITY_DEFERRED"));
    assertTrue(codes(r).contains("OPTIONAL_OMITTED"));
    clean();
  }
}
