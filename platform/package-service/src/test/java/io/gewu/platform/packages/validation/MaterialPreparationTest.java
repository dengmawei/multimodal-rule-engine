package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.PackageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.CheckStatus;
import io.gewu.platform.packages.loading.*;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Actual ZIP/JAR material only; no class definition, initialization or plugin execution. */
class MaterialPreparationTest {
  @TempDir Path temp;

  ValidationContext context() {
    return new ValidationContext(new Identity("t04-preparation"), temp, () -> false);
  }

  MaterialPreparer preparer() {
    return new MaterialPreparer(ValidationProfile.defaults());
  }

  PackageMaterial material(byte[] bytes) {
    return new PackageMaterial(
        "protected-original", () -> new ByteArrayInputStream(bytes), PackageDigest.ofBytes(bytes));
  }

  void empty() throws IOException {
    try (var files = Files.list(temp)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  void readsOriginalOnceAndRetainsAnIndependentVerifiedSnapshot() throws Exception {
    byte[] bytes = zip(valid());
    var opens = new AtomicInteger();
    var closes = new AtomicInteger();
    var source =
        new PackageMaterial(
            "protected-original",
            () -> {
              assertEquals(1, opens.incrementAndGet());
              return new ByteArrayInputStream(bytes) {
                public void close() {
                  closes.incrementAndGet();
                }
              };
            },
            PackageDigest.ofBytes(bytes));
    try (var prepared = preparer().prepare(source, context())) {
      assertEquals(1, opens.get());
      assertEquals(1, closes.get());
      assertEquals(bytes.length, prepared.byteSize());
      assertEquals(PackageDigest.ofBytes(bytes), prepared.digest());
      try (var in = prepared.openOriginal()) {
        assertArrayEquals(bytes, in.readAllBytes());
      }
      assertTrue(prepared.staticResult().staticChecksPassed());
      assertTrue(
          prepared.staticResult().report().checks().stream()
              .anyMatch(
                  c ->
                      c.checkId().equals("controlled-load")
                          && c.status() == CheckStatus.NOT_VERIFIED));
      assertTrue(
          prepared.staticResult().report().checks().stream()
              .anyMatch(
                  c ->
                      c.checkId().equals("java.spi-closure")
                          && c.status() == CheckStatus.NOT_VERIFIED));
    }
    empty();
  }

  @Test
  void cannotDeleteWhileAReaderStillOwnsTheSnapshot() throws Exception {
    var p = preparer().prepare(material(zip(valid())), context());
    var reader = p.openOriginal();
    assertThrows(IOException.class, p::close);
    assertTrue(reader.read() >= 0);
    reader.close();
    p.close();
    p.close();
    assertThrows(IOException.class, p::openOriginal);
    empty();
  }

  @Test
  void missingExpectedDigestIsRejectedBeforeOpeningTheSource() throws Exception {
    AtomicBoolean opened = new AtomicBoolean();
    var source =
        new PackageMaterial(
            "missing-binding",
            () -> {
              opened.set(true);
              return InputStream.nullInputStream();
            },
            null);
    assertThrows(IllegalArgumentException.class, () -> preparer().prepare(source, context()));
    assertFalse(opened.get());
    empty();
  }

  @Test
  void mismatchedDigestIsRejectedAndAllTemporaryDataRemoved() throws Exception {
    byte[] bytes = zip(valid());
    var source =
        new PackageMaterial(
            "changed",
            () -> new ByteArrayInputStream(bytes),
            PackageDigest.ofBytes(new byte[] {1}));
    var failure =
        assertThrows(ValidationFailure.class, () -> preparer().prepare(source, context()));
    assertEquals("DIGEST_MISMATCH", failure.diagnostic().code());
    empty();
  }

  @Test
  void failedStaticChecksCarryTheActualReportButNoPreparedMaterial() throws Exception {
    var entries = valid();
    entries.remove("frontend/index.html");
    var failure =
        assertThrows(
            MaterialPreparer.Rejected.class,
            () -> preparer().prepare(material(zip(entries)), context()));
    assertFalse(failure.result().staticChecksPassed());
    assertNotNull(failure.result().report());
    empty();
  }

  @Test
  void cancellationAndSourceFailureCloseAndCleanTheirResources() throws Exception {
    assertThrows(
        ValidationFailure.class,
        () ->
            preparer()
                .prepare(
                    material(zip(valid())),
                    new ValidationContext(new Identity("cancelled"), temp, () -> true)));
    empty();
    var closed = new AtomicBoolean();
    var source =
        new PackageMaterial(
            "interrupted",
            () ->
                new InputStream() {
                  public int read() throws IOException {
                    throw new IOException("source unavailable");
                  }

                  public void close() {
                    closed.set(true);
                  }
                },
            PackageDigest.ofBytes(new byte[0]));
    assertThrows(IOException.class, () -> preparer().prepare(source, context()));
    assertTrue(closed.get());
    empty();
  }

  @Test
  void preparationNeverRunsTheClassInitializer() throws Exception {
    String marker = "gewu.t03.plugin.executed", before = System.getProperty(marker);
    try (var ignored = preparer().prepare(material(zip(valid())), context())) {
      assertEquals(before, System.getProperty(marker));
    }
    empty();
  }
}
