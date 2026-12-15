package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.PackageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ReviewRegressionTest {
  @Test
  void malformedPointerEscapeCannotResolveAsALiteralPropertyName() throws Exception {
    var m = valid();
    m.put(
        "schemas/config.schema.json",
        text(
            "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"$defs\":{\"a~2b\":{\"type\":\"string\"}},\"$ref\":\"#/$defs/a~2b\"}"));
    var r = check(zip(m), ValidationProfile.defaults());
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("SCHEMA_REF"));
    m.put(
        "schemas/config.schema.json",
        text(
            new String(m.get("schemas/config.schema.json"), java.nio.charset.StandardCharsets.UTF_8)
                .replace("#/$defs/a~2b", "#/$defs/a~02b")));
    assertTrue(check(zip(m), ValidationProfile.defaults()).staticChecksPassed());
  }

  @Test
  void declarationCountCannotProduceAnUnboundedReport() throws Exception {
    var m = valid();
    String names =
        java.util.stream.IntStream.range(0, 300)
            .mapToObj(i -> "\"vendor.capability" + i + "\"")
            .collect(java.util.stream.Collectors.joining(","));
    m.put(
        "manifest.json",
        text(
            MANIFEST.replace(
                "\"providedCapabilities\":[]", "\"providedCapabilities\":[" + names + "]")));
    var r = check(zip(m), ValidationProfile.defaults());
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("CAPABILITY_LIMIT"));
  }

  @Test
  void aggregateSchemaBytesAreBoundedAcrossReferencedDocuments() throws Exception {
    var m = valid();
    String refs =
        java.util.stream.IntStream.range(0, 10)
            .mapToObj(i -> "{\"$ref\":\"d" + i + ".json\"}")
            .collect(java.util.stream.Collectors.joining(","));
    String prefix = "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",";
    m.put("schemas/config.schema.json", text(prefix + "\"allOf\":[" + refs + "]}"));
    for (int i = 0; i < 10; i++)
      m.put(
          "schemas/d" + i + ".json", text(prefix + "\"description\":\"" + "a".repeat(850) + "\"}"));
    var d = ValidationProfile.defaults();
    var small =
        new ValidationProfile(
            d.rawBytes(),
            d.expandedBytes(),
            d.entryBytes(),
            d.entries(),
            d.pathLength(),
            d.pathDepth(),
            1024,
            d.classBytes(),
            d.jars(),
            d.schemaNodes(),
            d.refDepth());
    var r = check(zip(m), small);
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("SCHEMA_LIMIT"));
  }

  @Test
  void thousandsOfDistinctPortableEntriesAndStoredZipRemainSupported() throws Exception {
    var m = valid();
    for (int i = 0; i < 7000; i++) m.put("frontend/assets/item-" + i + ".txt", new byte[0]);
    assertTrue(check(zip(m), ValidationProfile.defaults()).staticChecksPassed());
    var bytes = new ByteArrayOutputStream();
    try (var z = new java.util.zip.ZipOutputStream(bytes)) {
      for (var f : valid().entrySet()) {
        var e = new java.util.zip.ZipEntry(f.getKey());
        e.setMethod(java.util.zip.ZipEntry.STORED);
        e.setSize(f.getValue().length);
        var crc = new java.util.zip.CRC32();
        crc.update(f.getValue());
        e.setCrc(crc.getValue());
        z.putNextEntry(e);
        z.write(f.getValue());
        z.closeEntry();
      }
    }
    assertTrue(check(bytes.toByteArray(), ValidationProfile.defaults()).staticChecksPassed());
    try (var files = Files.list(temp)) {
      assertEquals(0, files.count());
    }
  }

  @TempDir Path temp;

  StaticValidationResult check(byte[] b, ValidationProfile p) {
    return new StaticPackageValidator(p)
        .validate(
            new PackageMaterial("review-fixture", () -> new ByteArrayInputStream(b), null),
            new ValidationContext(new Identity("review-report"), temp, () -> false));
  }

  @Test
  void noncanonicalJarManifestCannotHideAgentOrCrossJarPath() throws Exception {
    var m = valid();
    m.put(
        "backend/lib/agent.jar",
        jar(
            Map.of(
                "meta-inf/manifest.mf",
                text(
                    "Manifest-Version: 1.0\r\n"
                        + "Premain-Class: example.Planner\r\n"
                        + "Class-Path: remote.jar\r\n\r\n"))));
    assertFalse(check(zip(m), ValidationProfile.defaults()).staticChecksPassed());
  }

  @Test
  void literalDotsInInternalClassNameCannotMatchDeclaredBinaryName() throws Exception {
    var m = valid();
    m.put(
        "backend/operator.jar",
        jar(
            Map.of(
                "example/Planner.class",
                clazz("example.Planner", 61),
                "example/Factory.class",
                clazz("example/Factory", 61))));
    assertFalse(check(zip(m), ValidationProfile.defaults()).staticChecksPassed());
  }

  @Test
  void schemaBudgetIncludesLargeAnnotationTreesBeforeLibraryValidation() throws Exception {
    var m = valid();
    m.put(
        "schemas/config.schema.json",
        text(
            SCHEMA.substring(0, SCHEMA.lastIndexOf('}'))
                + ",\"examples\":["
                + String.join(",", Collections.nCopies(200, "0"))
                + "]}"));
    var d = ValidationProfile.defaults();
    var small =
        new ValidationProfile(
            d.rawBytes(),
            d.expandedBytes(),
            d.entryBytes(),
            d.entries(),
            d.pathLength(),
            d.pathDepth(),
            d.jsonBytes(),
            d.classBytes(),
            d.jars(),
            4,
            d.refDepth());
    var r = check(zip(m), small);
    assertFalse(r.staticChecksPassed());
    assertTrue(StaticPackageValidatorTest.codes(r).contains("SCHEMA_LIMIT"));
  }

  @Test
  void centralDiskStartMustBeZero() throws Exception {
    byte[] b = zip(valid());
    for (int i = 0; i < b.length - 46; i++)
      if (signature(b, i, 0x02014b50)) {
        b[i + 34] = 1;
        break;
      }
    assertFalse(check(b, ValidationProfile.defaults()).staticChecksPassed());
  }

  @Test
  void ignoredBytesInsideDeclaredDeflatePayloadAreRejected() throws Exception {
    byte[] b = zip(valid());
    int firstCentral = -1;
    for (int i = 0; i < b.length - 46; i++)
      if (signature(b, i, 0x02014b50)) {
        firstCentral = i;
        break;
      }
    assertTrue(firstCentral > 0);
    int compressed = (int) u32(b, firstCentral + 20),
        nl = u16(b, 26),
        xl = u16(b, 28),
        insert = 30 + nl + xl + compressed;
    byte[] changed = new byte[b.length + 1];
    System.arraycopy(b, 0, changed, 0, insert);
    System.arraycopy(b, insert, changed, insert + 1, b.length - insert);
    // Extra byte is before the signed data descriptor; make headers internally agree with the lie.
    put32(changed, insert + 1 + 8, compressed + 1);
    for (int i = firstCentral + 1; i < changed.length - 46; i++)
      if (signature(changed, i, 0x02014b50)) {
        long offset = u32(changed, i + 42);
        if (offset == 0) put32(changed, i + 20, compressed + 1);
        else put32(changed, i + 42, offset + 1);
      }
    put32(changed, changed.length - 6, firstCentral + 1);
    assertFalse(check(changed, ValidationProfile.defaults()).staticChecksPassed());
  }

  private static boolean signature(byte[] b, int p, int signature) {
    return u32(b, p) == Integer.toUnsignedLong(signature);
  }

  private static int u16(byte[] b, int p) {
    return (b[p] & 255) | ((b[p + 1] & 255) << 8);
  }

  private static long u32(byte[] b, int p) {
    return Integer.toUnsignedLong(
        (b[p] & 255) | ((b[p + 1] & 255) << 8) | ((b[p + 2] & 255) << 16) | (b[p + 3] << 24));
  }

  private static void put32(byte[] b, int p, long value) {
    for (int k = 0; k < 4; k++) b[p + k] = (byte) (value >>> (k * 8));
  }
}
