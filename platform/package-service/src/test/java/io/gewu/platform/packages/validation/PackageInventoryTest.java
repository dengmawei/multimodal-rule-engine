package io.gewu.platform.packages.validation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.materials.PackageInventory;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackageInventoryTest {
  @TempDir Path root;

  StaticValidationResult validate(Map<String, byte[]> files) throws Exception {
    byte[] bytes = PackageFixtures.zip(files);
    return new StaticPackageValidator(ValidationProfile.defaults())
        .validate(
            new PackageMaterial(
                "inventory-test",
                () -> new ByteArrayInputStream(bytes),
                PackageDigest.ofBytes(bytes)),
            new ValidationContext(new Identity("inventory-report"), root, () -> false));
  }

  @Test
  void exactInventorySurvivesTemporaryExtractionCleanupWithoutHostPaths() throws Exception {
    var files = PackageFixtures.valid();
    var result = validate(files);
    assertTrue(result.staticChecksPassed());
    var inventory = Objects.requireNonNull(result.inventory());
    assertEquals(result.report().packageDigest(), inventory.packageDigest());
    assertEquals(ValidationProfile.ID, inventory.profileId());
    assertEquals(ValidationProfile.defaults().description(), inventory.profileDescription());
    assertEquals(files.size(), inventory.entries().size());
    for (var entry : inventory.entries()) {
      byte[] bytes = files.get(entry.path().value());
      assertNotNull(bytes);
      assertEquals(bytes.length, entry.byteSize());
      assertEquals(PackageDigest.ofBytes(bytes), entry.digest());
    }
    assertEquals("example.test.counter", inventory.manifest().operatorType());
    try (var paths = Files.list(root)) {
      assertEquals(0, paths.count());
    }
    assertTrue(
        Arrays.stream(PackageInventory.Entry.class.getRecordComponents())
            .noneMatch(c -> Path.class.isAssignableFrom(c.getType())));
    assertThrows(UnsupportedOperationException.class, () -> inventory.entries().clear());
  }

  @Test
  void inventoryFingerprintIsOrderIndependentButBindsProfileAndEveryResource() throws Exception {
    var original = validate(PackageFixtures.valid()).inventory();
    var reversed = new ArrayList<>(original.entries());
    Collections.reverse(reversed);
    var reordered =
        new PackageInventory(
            original.packageDigest(),
            original.profileId(),
            original.profileDescription(),
            original.manifest(),
            reversed);
    assertEquals(original.inventoryDigest(), reordered.inventoryDigest());
    var changedProfile =
        new PackageInventory(
            original.packageDigest(),
            original.profileId(),
            original.profileDescription() + "-changed",
            original.manifest(),
            reversed);
    assertNotEquals(original.inventoryDigest(), changedProfile.inventoryDigest());
    var altered = new ArrayList<>(original.entries());
    var first = altered.get(0);
    altered.set(0, new PackageInventory.Entry(first.path(), first.byteSize() + 1, first.digest()));
    assertNotEquals(
        original.inventoryDigest(),
        new PackageInventory(
                original.packageDigest(),
                original.profileId(),
                original.profileDescription(),
                original.manifest(),
                altered)
            .inventoryDigest());
  }

  @Test
  void invalidStaticMaterialNeverExportsAnInstallableInventory() throws Exception {
    var files = PackageFixtures.valid();
    files.remove("frontend/index.html");
    var result = validate(files);
    assertFalse(result.staticChecksPassed());
    assertNull(result.inventory());
  }

  @Test
  void inventoryDigestAlsoBindsParsedManifestSemantics() throws Exception {
    var original = validate(PackageFixtures.valid()).inventory();
    var codec = new io.gewu.platform.json.ManifestJsonCodec();
    var changed =
        codec.read(
            codec
                .write(original.manifest())
                .replace("example.test.counter", "example.test.renamed"));
    var inventory =
        new PackageInventory(
            original.packageDigest(),
            original.profileId(),
            original.profileDescription(),
            changed,
            original.entries());
    assertNotEquals(original.inventoryDigest(), inventory.inventoryDigest());
  }

  @Test
  void duplicateCaseAndFileParentAliasesCannotEnterInventory() throws Exception {
    var original = validate(PackageFixtures.valid()).inventory();
    for (String path : List.of("MANIFEST.JSON", "frontend")) {
      var aliases = new ArrayList<>(original.entries());
      aliases.add(
          new PackageInventory.Entry(new PackagePath(path), 0, PackageDigest.ofBytes(new byte[0])));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new PackageInventory(
                  original.packageDigest(),
                  original.profileId(),
                  original.profileDescription(),
                  original.manifest(),
                  aliases));
    }
  }
}
