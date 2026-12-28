package io.gewu.platform.packages.loading;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.validation.StaticValidationResult;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.packages.validation.archive.ArchiveReader;
import io.gewu.platform.packages.validation.archive.Workspace;
import java.io.*;
import java.nio.file.Files;

/** Host-owned snapshot, not a trusted/executable plugin or an installation result. */
public final class PreparedMaterial implements AutoCloseable {
  private final Workspace workspace;
  private final ArchiveReader.Snapshot snapshot;
  private final StaticValidationResult staticResult;
  private final ValidationProfile profile;
  private final long validationNanos;
  private int readers;
  private boolean closing, closed;

  PreparedMaterial(
      Workspace workspace,
      ArchiveReader.Snapshot snapshot,
      StaticValidationResult result,
      ValidationProfile profile,
      long validationNanos) {
    this.validationNanos = validationNanos;
    this.workspace = workspace;
    this.snapshot = snapshot;
    this.staticResult = result;
    this.profile = java.util.Objects.requireNonNull(profile);
  }

  /** 仅读取本次实际静态检查耗时，不参与材料身份或授权。 */
  public long validationNanos() { return validationNanos; }

  public PackageDigest digest() {
    return snapshot.digest();
  }

  public long byteSize() {
    return snapshot.bytes();
  }

  public StaticValidationResult staticResult() {
    return staticResult;
  }

  public ValidationProfile profile() {
    return profile;
  }

  /** No writable path is exported. Reads prevent cleanup until their own stream is closed. */
  public synchronized InputStream openOriginal() throws IOException {
    if (closing || closed) throw new IOException("PREPARED_MATERIAL_CLOSED");
    var input = Files.newInputStream(snapshot.path());
    readers++;
    return new FilterInputStream(input) {
      private boolean released;

      @Override
      public void close() throws IOException {
        synchronized (PreparedMaterial.this) {
          if (released) return;
          super.close();
          readers--;
          released = true;
        }
      }
    };
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) return;
    if (readers != 0) throw new IOException("PREPARED_MATERIAL_STILL_REFERENCED");
    closing = true;
    workspace.close();
    closed = true;
  }
}
