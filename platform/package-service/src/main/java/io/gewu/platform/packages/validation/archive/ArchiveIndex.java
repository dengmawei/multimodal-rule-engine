package io.gewu.platform.packages.validation.archive;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.validation.ValidationFailure;
import java.nio.file.Path;
import java.util.*;

public record ArchiveIndex(Map<String, Entry> entries) {
  public ArchiveIndex {
    entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
  }

  public record Entry(
      String name, boolean directory, Path content, long bytes, PackageDigest digest) {}

  public Entry requireFile(String name) {
    Entry e = entries.get(name);
    if (e == null || e.directory())
      throw ValidationFailure.of(
          "MISSING_FILE", name, "Required package file is absent or a directory");
    return e;
  }
}
