package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.PackageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ArchiveAdversarialTest {
  @TempDir Path temp;

  StaticValidationResult check(byte[] b) {
    return new StaticPackageValidator(ValidationProfile.defaults())
        .validate(
            new PackageMaterial("adversarial", () -> new ByteArrayInputStream(b), null),
            new ValidationContext(new Identity("report-adversarial"), temp, () -> false));
  }

  @TestFactory
  Stream<DynamicTest> archiveExtensionsAndAmbiguity() {
    return List.of(
            "preamble",
            "trailing",
            "encrypted",
            "local-name",
            "local-extra",
            "crc",
            "central-count")
        .stream()
        .map(
            kind ->
                DynamicTest.dynamicTest(
                    kind,
                    () -> {
                      byte[] b = zip(valid());
                      switch (kind) {
                        case "preamble" -> {
                          byte[] x = new byte[b.length + 1];
                          System.arraycopy(b, 0, x, 1, b.length);
                          b = x;
                        }
                        case "trailing" -> b = Arrays.copyOf(b, b.length + 1);
                        case "encrypted" -> b[6] |= 1;
                        case "local-name" -> b[30] = 'x';
                        case "local-extra" -> {
                          int nl = (b[26] & 255) | ((b[27] & 255) << 8);
                          int el = (b[28] & 255) | ((b[29] & 255) << 8);
                          assertTrue(el > 0);
                          b[30 + nl] = 0x0d;
                          b[31 + nl] = 0;
                        }
                        case "crc" -> {
                          for (int i = 0; i < b.length - 46; i++)
                            if (b[i] == 0x50
                                && b[i + 1] == 0x4b
                                && b[i + 2] == 1
                                && b[i + 3] == 2) {
                              b[i + 16] ^= 1;
                              break;
                            }
                        }
                        case "central-count" -> {
                          b[b.length - 12]++;
                          b[b.length - 14]++;
                        }
                      }
                      var r = check(b);
                      assertFalse(r.staticChecksPassed(), kind);
                      try (var files = Files.list(temp)) {
                        assertEquals(0, files.count());
                      }
                    }));
  }
}
