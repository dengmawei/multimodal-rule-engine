package io.gewu.platform.contracts;

import java.util.*;

final class Checks {
  private Checks() {}

  static String text(String s, String name) {
    if (s == null
        || s.isBlank()
        || s.length() > 1024
        || s.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(name + " must be nonblank bounded text");
    return s;
  }

  static String token(String s, String name) {
    text(s, name);
    if (!s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))
      throw new IllegalArgumentException(name + " is invalid");
    return s;
  }

  static <T> T required(T x, String name) {
    if (x == null) throw new IllegalArgumentException(name + " is required");
    return x;
  }

  static Set<String> capabilities(Set<String> x) {
    required(x, "capabilities");
    x.forEach(v -> token(v, "capability"));
    return Set.copyOf(x);
  }
}
