package io.gewu.platform.packages.validation.archive;

import io.gewu.platform.contracts.PackagePath;
import io.gewu.platform.packages.validation.*;
import java.text.Normalizer;
import java.util.*;

public final class ArchivePaths {
  private ArchivePaths() {}

  public static String validate(String raw, boolean directory, ValidationProfile p) {
    String name = directory && raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    try {
      if (name.length() > p.pathLength() || name.split("/", -1).length > p.pathDepth())
        throw new IllegalArgumentException();
      new PackagePath(name);
      if (!Normalizer.isNormalized(name, Normalizer.Form.NFC)) throw new IllegalArgumentException();
      for (String segment : name.split("/")) {
        if (segment.matches(".*[<>\"|?*].*")
            || segment.chars().anyMatch(c -> Character.isISOControl(c) || c == 127))
          throw new IllegalArgumentException();
        String base = segment.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        if (base.matches("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]"))
          throw new IllegalArgumentException();
      }
      return name;
    } catch (IllegalArgumentException ex) {
      throw ValidationFailure.of(
          "UNSAFE_PATH", null, "Archive entry path violates portable relative path profile");
    }
  }

  public static void add(
      Map<String, Boolean> index, Set<String> parents, String name, boolean directory) {
    String key = name.toLowerCase(Locale.ROOT);
    if (index.containsKey(key))
      throw ValidationFailure.of(
          "PATH_COLLISION", null, "Duplicate, case-folded or file/directory collision");
    for (int i = key.indexOf('/'); i >= 0; i = key.indexOf('/', i + 1)) {
      String parent = key.substring(0, i);
      if (Boolean.FALSE.equals(index.get(parent)))
        throw ValidationFailure.of("PATH_COLLISION", null, "File used as parent directory");
      parents.add(parent);
    }
    if (!directory && parents.contains(key))
      throw ValidationFailure.of("PATH_COLLISION", null, "File shadows an existing child path");
    index.put(key, directory);
  }
}
