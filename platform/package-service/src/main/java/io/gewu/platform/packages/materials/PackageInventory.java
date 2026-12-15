package io.gewu.platform.packages.materials;

import io.gewu.platform.contracts.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Immutable, host-path-free file inventory from the validated original package. Internal only. */
public record PackageInventory(
    PackageDigest packageDigest,
    String profileId,
    String profileDescription,
    Manifest manifest,
    List<Entry> entries) {
  public static final int MAX_ENTRIES = 65536;

  public PackageInventory {
    Objects.requireNonNull(packageDigest);
    new Identity(profileId);
    Objects.requireNonNull(manifest);
    if (profileDescription == null
        || profileDescription.isBlank()
        || profileDescription.length() > 4096)
      throw new IllegalArgumentException("invalid profile description");
    entries =
        Objects.requireNonNull(entries).stream()
            .sorted(Comparator.comparing(e -> e.path().value()))
            .toList();
    if (entries.isEmpty() || entries.size() > MAX_ENTRIES)
      throw new IllegalArgumentException("inventory size limit");
    var paths = new HashSet<String>();
    for (var entry : entries)
      if (!paths.add(entry.path().value().toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException("duplicate inventory path");
    for (var entry : entries) {
      String path = entry.path().value().toLowerCase(Locale.ROOT);
      for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1))
        if (paths.contains(path.substring(0, slash)))
          throw new IllegalArgumentException("file parent collision");
    }
    var exact = new HashSet<String>();
    entries.forEach(e -> exact.add(e.path().value()));
    if (manifest.backend().extensionSchemas().stream().anyMatch(path -> !exact.contains(path.value())))
      throw new IllegalArgumentException("extension schema inventory file missing");
    for (var path :
        List.of(
            new PackagePath("manifest.json"),
            manifest.definition(),
            manifest.configSchema(),
            manifest.backend().entryJar(),
            manifest.frontend().entry()))
      if (!exact.contains(path.value()))
        throw new IllegalArgumentException("required inventory file missing");
  }

  public record Entry(PackagePath path, long byteSize, PackageDigest digest) {
    public Entry {
      Objects.requireNonNull(path);
      Objects.requireNonNull(digest);
      if (byteSize < 0) throw new IllegalArgumentException("negative resource size");
    }
  }

  /**
   * Stable binary field framing; no dependency on JVM map order, JSON formatting or local paths.
   */
  public PackageDigest inventoryDigest() {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var out =
          new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
        boolean extensions = !manifest.backend().extensionSchemas().isEmpty();
        field(out, extensions ? "package-extension-inventory-v2" : "wp01-inventory-1");
        field(out, packageDigest.value());
        field(out, profileId);
        field(out, profileDescription);
        manifest(out, manifest);
        if (extensions) {
          var backend = manifest.backend();
          out.writeInt(backend.codecs().size());
          for (var codec : backend.codecs()) {
            field(out, codec.id());
            field(out, codec.interfaceProfile());
            field(out, codec.implementationClass());
            field(out, codec.formatVersion());
            field(out, codec.valueSchema().value());
          }
          out.writeInt(backend.asyncOperations().size());
          for (var op : backend.asyncOperations()) {
            field(out, op.id());
            field(out, op.interfaceProfile());
            field(out, op.implementationClass());
            field(out, op.operationRevision());
            field(out, op.parameterSchema().value());
            field(out, op.resultSchema().value());
            field(out, op.continuationSchema().value());
            field(out, op.effectMode());
            strings(out, op.requestedCapabilities().stream().sorted().toList());
          }
        }
        out.writeInt(entries.size());
        for (var entry : entries) {
          field(out, entry.path().value());
          out.writeLong(entry.byteSize());
          field(out, entry.digest().value());
        }
      }
      return new PackageDigest("sha256:" + HexFormat.of().formatHex(digest.digest()));
    } catch (IOException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void field(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static void manifest(DataOutputStream out, Manifest m) throws IOException {
    field(out, m.packageFormatVersion());
    field(out, m.packageId());
    field(out, m.packageVersion());
    field(out, m.operatorType());
    field(out, m.definition().value());
    field(out, m.configSchema().value());
    var c = m.compatibility();
    out.writeInt(c.backendSdkMajor());
    out.writeInt(c.frontendBridgeMajor());
    out.writeInt(c.javaRelease());
    field(out, c.contractProfile());
    strings(out, m.requiredCapabilities().stream().sorted().toList());
    strings(out, m.providedCapabilities().stream().sorted().toList());
    out.writeInt(m.optionalCapabilities().size());
    for (String key : m.optionalCapabilities().keySet().stream().sorted().toList()) {
      field(out, key);
      field(out, m.optionalCapabilities().get(key).name());
    }
    var b = m.backend();
    field(out, b.mode());
    field(out, b.entryJar().value());
    nullable(out, b.dependencyDirectory() == null ? null : b.dependencyDirectory().value());
    field(out, b.plannerClass());
    field(out, b.factoryClass());
    var f = m.frontend();
    field(out, f.mode());
    field(out, f.entry().value());
    nullable(out, f.previewContextProfile());
    strings(out, f.requestedCapabilities().stream().sorted().toList());
    nullable(out, m.displayName());
    nullable(out, m.description());
    strings(out, m.category());
    out.writeInt(m.annotations().size());
    for (String key : m.annotations().keySet().stream().sorted().toList()) {
      field(out, key);
      field(out, m.annotations().get(key));
    }
  }

  private static void strings(DataOutputStream out, List<String> values) throws IOException {
    out.writeInt(values.size());
    for (String value : values) field(out, value);
  }

  private static void nullable(DataOutputStream out, String value) throws IOException {
    out.writeBoolean(value != null);
    if (value != null) field(out, value);
  }
}
