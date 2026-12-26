package io.gewu.platform.contracts;

import java.security.*;
import java.util.HexFormat;

public record PackageDigest(String value) {
  public PackageDigest {
    if (value == null || value.length() != 71 || !value.startsWith("sha256:"))
      throw new IllegalArgumentException("invalid packageDigest");
    for (int i = 7; i < value.length(); i++) {
      char c = value.charAt(i);
      if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f'))
        throw new IllegalArgumentException("invalid packageDigest");
    }
  }

  /**
   * Hashes bytes exactly as received; archive inspection and streaming size limits belong to
   * T02/T03.
   */
  public static PackageDigest ofBytes(byte[] bytes) {
    Checks.required(bytes, "bytes");
    try {
      return new PackageDigest(
          "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
