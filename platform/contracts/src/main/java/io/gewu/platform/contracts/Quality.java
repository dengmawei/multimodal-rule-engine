package io.gewu.platform.contracts;

import java.util.*;

/** Explicit quality evidence; absence/unknown is never promoted to original valid data. */
public record Quality(Set<String> flags, String method, List<Identity> origins) {
  public Quality {
    flags = Set.copyOf(Objects.requireNonNull(flags));
    if (flags.isEmpty() || flags.size() > 32)
      throw new IllegalArgumentException("bounded nonempty quality flags required");
    flags.forEach(f -> Checks.token(f, "quality flag"));
    if (method != null) Checks.text(method, "quality method");
    origins = List.copyOf(Objects.requireNonNull(origins));
    if (origins.size() > 256) throw new IllegalArgumentException("bounded provenance required");
  }

  public static Quality unknown() {
    return new Quality(Set.of("UNKNOWN"), null, List.of());
  }
}
