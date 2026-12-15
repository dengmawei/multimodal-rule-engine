package io.gewu.platform.contracts;

/**
 * Lexical package-relative path only; not a filesystem authorization or archive-entry safety proof.
 */
public record PackagePath(String value) {
  public PackagePath {
    Checks.text(value, "package path");
    if (value.startsWith("/") || value.contains("\\") || value.contains(":") || value.contains("%"))
      throw new IllegalArgumentException("invalid package path");
    for (String segment : value.split("/", -1))
      if (segment.isBlank()
          || segment.equals(".")
          || segment.equals("..")
          || !segment.equals(segment.strip())
          || segment.endsWith(".")) throw new IllegalArgumentException("invalid path segment");
  }
}
