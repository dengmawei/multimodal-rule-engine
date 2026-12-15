package io.gewu.platform.packages.preview.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.materials.PackageInventory;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Semaphore;

/**
 * Reads only admitted frontend files from an immutable original. No class loading, public object
 * URLs or implicit cache authorization. Returned bytes no longer depend on the original material.
 */
public final class PreviewResourceReader {
  public record Resource(byte[] bytes, PackageDigest digest) {
    public Resource { bytes = bytes.clone(); Objects.requireNonNull(digest); }
    @Override public byte[] bytes() { return bytes.clone(); }
  }
  private final PreviewGrantStore grants;
  private final AdmissionStore materials;
  private final InstallationStore catalog;
  private final ObjectStore objects;
  private final Path temp;
  private final ValidationProfile profile;
  private final PreviewRead.Owner owner;
  private final int resourceBytes;
  private final Semaphore slots;
  private record ClosedRead(Scope scope, String grantId, String readId) {}
  // Only positive local evidence, never a guess based on TTL. Slots bound unresolved evidence.
  private final Set<ClosedRead> closedReads = java.util.concurrent.ConcurrentHashMap.newKeySet();

  public PreviewResourceReader(PreviewGrantStore grants, AdmissionStore materials,
      InstallationStore catalog, ObjectStore objects, Path privateTemp, ValidationProfile profile,
      PreviewRead.Owner owner, int resourceBytes, int concurrentReads) {
    this.grants = Objects.requireNonNull(grants); this.materials = Objects.requireNonNull(materials);
    this.catalog = Objects.requireNonNull(catalog); this.objects = Objects.requireNonNull(objects);
    this.temp = Objects.requireNonNull(privateTemp); this.profile = Objects.requireNonNull(profile);
    this.owner = Objects.requireNonNull(owner);
    if (resourceBytes < 1 || resourceBytes > profile.entryBytes() || concurrentReads < 1 || concurrentReads > 64)
      throw new IllegalArgumentException("bounded resource reading required");
    this.resourceBytes = resourceBytes; slots = new Semaphore(concurrentReads);
  }

  /** 资源内容必须来自精确包摘要和受保护材料。读取结束与引用释放分别确认，异常不能无条件释放仍在使用的材料。 */
  public Resource read(Scope scope, String grantId, String tokenHash, String path, long nowMillis)
      throws IOException {
    validatePath(path);
    return withArchive(scope, grantId, tokenHash, nowMillis, (actualIndex, index, context) -> {
      var expected = index.entries().stream().filter(e -> e.path().value().equals(path)).findFirst()
          .orElseThrow(() -> new AdmissionException("RESOURCE_NOT_FOUND", 404));
      if (expected.byteSize() > resourceBytes) throw new AdmissionException("RESOURCE_SIZE_LIMIT", 413);
      var actual = actualIndex.requireFile(path);
      if (actual.bytes() != expected.byteSize() || !actual.digest().equals(expected.digest())) throw changed();
      byte[] bytes;
      try (var input = Files.newInputStream(actual.content())) { bytes = input.readNBytes(resourceBytes + 1); }
      if (bytes.length != expected.byteSize() || !PackageDigest.ofBytes(bytes).equals(expected.digest())) throw changed();
      return new Resource(bytes, expected.digest());
    });
  }

  /** 只读已验证清单指定的配置说明，沿用原包读取引用和摘要复核。页面不得传入文件路径。 */
  public String configurationSchema(Scope scope, String grantId, String tokenHash, long nowMillis) throws IOException {
    return withArchive(scope, grantId, tokenHash, nowMillis, (archive, inventory, context) -> {
      var entry = archive.requireFile(inventory.manifest().configSchema().value());
      // 留出响应封装和转义预算。复杂大表单仍能使用随包页面。
      if (entry.bytes() > 32768) throw new AdmissionException("CONFIG_SCHEMA_LIMIT", 413);
      var bytes = Files.readAllBytes(entry.content());
      if (bytes.length != entry.bytes() || !PackageDigest.ofBytes(bytes).equals(entry.digest())) throw changed();
      return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    });
  }

  /** Internal authenticated use; never exposed by the plugin-origin resource endpoint. */
  public SchemaConfigurationValidator.Result validateConfiguration(Scope scope, String grantId,
      String tokenHash, String configJson, long nowMillis) throws IOException {
    return withArchive(scope, grantId, tokenHash, nowMillis, (archive, inventory, context) -> {
      if (!inventory.manifest().frontend().requestedCapabilities().contains("config.validate"))
        throw new AdmissionException("PREVIEW_CAPABILITY_UNAVAILABLE", 409);
      return new SchemaConfigurationValidator(profile, 100000).validate(archive,
          inventory.manifest().configSchema().value(), configJson, context);
    });
  }

  @FunctionalInterface private interface ArchiveUse<T> {
    T apply(ArchiveIndex archive, PackageInventory inventory, ValidationContext context) throws IOException;
  }
  private <T> T withArchive(Scope scope, String grantId, String tokenHash, long nowMillis, ArchiveUse<T> use)
      throws IOException {
    if (!slots.tryAcquire()) throw new AdmissionException("RESOURCE_READER_BUSY", 429);
    var responsibility = new ClosedRead(scope, grantId, UUID.randomUUID().toString());
    boolean[] retainSlot = {false};
    try {
      String readId = responsibility.readId();
      // An uncertain begin must be queried, never blindly reused to authorize another read.
      try { grants.beginRead(scope, grantId, readId, tokenHash, owner, nowMillis); }
      catch (io.gewu.platform.packages.admission.AdmissionException rejected) { throw rejected; }
      catch (RuntimeException | Error unknown) {
        retainSlot[0] = true; closedReads.add(responsibility); // No source open was attempted.
        throw unknown;
      }
      boolean opened = false;
      boolean[] closed = {false};
      Throwable failed = null;
      try (var workspace = new Workspace(temp)) {
        var grant = grants.get(scope, grantId);
        var index = catalog.inventory(scope, grant.operationId());
        if (!index.packageDigest().value().equals(grant.digest())) throw changed();
        var source = materials.get(scope, grant.sourceOperationId());
        if (!Admission.READY.equals(source.phase()) || !source.digest().equals(grant.digest())) throw changed();
        var archive = new ArchiveReader();
        var context = new ValidationContext(new Identity(readId), temp, () -> false);
        ArchiveReader.Snapshot snapshot;
        var original = objects.open(source.objectKey(), source.versionId());
        opened = true;
        // The wrapper records positive close evidence. A close exception must retain the read use.
        try (var stream = new FilterInputStream(original.stream()) {
          @Override public void close() throws IOException { super.close(); closed[0] = true; }
        }) {
          if (original.size() != source.byteSize()) throw changed();
          var material = new PackageMaterial(readId, () -> new FilterInputStream(stream) {
            @Override public void close() { /* outer scope owns the actual close */ }
          }, new PackageDigest(grant.digest()));
          snapshot = archive.snapshot(material, workspace, profile, context);
        }
        if (!snapshot.digest().value().equals(grant.digest()) || snapshot.bytes() != source.byteSize()) throw changed();
        var actual = archive.read(snapshot.path(), workspace, new Budget(profile), context);
        return use.apply(actual, index, context);
      } catch (IOException | RuntimeException | Error failure) {
        failed = failure;
        throw failure;
      } finally {
        if (!opened || closed[0]) {
          try { grants.endRead(scope, grantId, readId, owner); }
          catch (RuntimeException | Error completionFailure) {
            retainSlot[0] = true; closedReads.add(responsibility);
            if (failed == null) throw completionFailure;
            failed.addSuppressed(completionFailure);
          }
        }
      }
    } finally { if (!retainSlot[0]) slots.release(); }
  }

  private static AdmissionException changed() { return new AdmissionException("RESOURCE_MATERIAL_CHANGED", 409); }
  /**
   * Called after durable close/revocation, only on the original non-cloned local host workspace.
   * TTL, missing remote telemetry and a matching configured host name are not death evidence.
   * A still-live or uninspectable process retains its read. No processes are killed here.
   */
  public void recoverClosedReads(Scope scope, String grantId) {
    var grant = grants.get(scope, grantId);
    if (grant.state().equals("ACTIVE") && !grants.closeRequested(scope, grant.serviceActor(), grantId))
      throw new AdmissionException("PREVIEW_NOT_REVOKED", 409);
    // The durable close gate/revocation excludes a new grant read. A missing row is now
    // a confirmed non-admission for this completed local attempt, not a release ACK.
    for (var pending : closedReads) {
      if (!pending.scope().equals(scope) || !pending.grantId().equals(grantId)) continue;
      try { grants.endRead(scope, grantId, pending.readId(), owner); }
      catch (AdmissionException missing) {
        if (!missing.code().equals("PREVIEW_READ_NOT_FOUND")) throw missing;
      }
      if (closedReads.remove(pending)) slots.release();
    }
    for (var read : grants.pendingReads(scope, grantId, owner.hostFingerprint(), 256)) {
      if (!read.hostFingerprint().equals(owner.hostFingerprint())) continue;
      boolean terminated;
      try {
        var process = ProcessHandle.of(read.processId());
        if (process.isEmpty() || !process.get().isAlive()) terminated = true;
        else {
          var start = process.get().info().startInstant();
          terminated = start.isPresent() && !start.get().equals(java.time.Instant.parse(read.processStart()));
        }
      } catch (SecurityException unknown) { terminated = false; }
      if (terminated) grants.endRead(scope, grantId, read.readId(), read.owner());
    }
  }
  private static void validatePath(String path) {
    try {
      new PackagePath(path);
      String[] parts = path.split("/", -1);
      if (parts.length < 2 || !parts[0].equals("frontend") || path.contains("?") || path.contains("#")
          || path.chars().anyMatch(c -> c < 32 || c == 127)) throw new IllegalArgumentException();
    } catch (IllegalArgumentException | NullPointerException invalid) {
      throw new AdmissionException("RESOURCE_PATH_INVALID", 400);
    }
  }
}
