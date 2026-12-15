package io.gewu.platform.contracts;

import java.math.BigInteger;

/**
 * Nonnegative canonical decimal string, bounded to 128 digits; never serialized as a JSON number.
 */
public record Revision(String value) implements Comparable<Revision> {
  public Revision {
    if (value == null || !value.matches("0|[1-9][0-9]{0,127}"))
      throw new IllegalArgumentException("invalid revision");
  }

  public int compareTo(Revision other) {
    return new BigInteger(value).compareTo(new BigInteger(other.value));
  }
}
