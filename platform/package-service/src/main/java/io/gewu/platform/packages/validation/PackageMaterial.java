package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.PackageDigest;
import java.io.*;
import java.util.Objects;

/**
 * Caller supplies a read-only stable source; validator opens once and owns/closes that stream.
 * sourceIdentity is a locator correlation, never proof of upload, authorization or persistence.
 */
public record PackageMaterial(
    String sourceIdentity, StreamSource source, PackageDigest expectedDigest) {
  public PackageMaterial {
    if (sourceIdentity == null || sourceIdentity.isBlank() || sourceIdentity.length() > 256)
      throw new IllegalArgumentException("source identity required");
    Objects.requireNonNull(source);
  }

  @FunctionalInterface
  public interface StreamSource {
    InputStream open() throws IOException;
  }
}
