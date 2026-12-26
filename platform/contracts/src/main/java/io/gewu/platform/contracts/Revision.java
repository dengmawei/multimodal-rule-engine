package io.gewu.platform.contracts;

import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * Nonnegative canonical decimal string, bounded to 128 digits; never serialized as a JSON number.
 */
public record Revision(String value) implements Comparable<Revision> {
  private static final Pattern DECIMAL = Pattern.compile("0|[1-9][0-9]{0,127}");

  public Revision {
    if (value == null || !DECIMAL.matcher(value).matches())
      throw new IllegalArgumentException("invalid revision");
  }

  public int compareTo(Revision other) {
    return new BigInteger(value).compareTo(new BigInteger(other.value));
  }
}
