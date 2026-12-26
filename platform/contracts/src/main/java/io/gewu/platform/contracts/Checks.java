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
    // 热路径只扫描一次。首字符限 ASCII 字母数字，其后另允许 . _ : -，与原令牌语法一致。
    if (s == null || s.isEmpty() || s.length() > 128) return invalidToken(s, name);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9') continue;
      if (i == 0 || c != '.' && c != '_' && c != ':' && c != '-') return invalidToken(s, name);
    }
    return s;
  }

  private static String invalidToken(String s, String name) {
    text(s, name);
    throw new IllegalArgumentException(name + " is invalid");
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
