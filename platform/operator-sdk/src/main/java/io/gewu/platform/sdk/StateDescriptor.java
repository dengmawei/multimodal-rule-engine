package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.time.Duration;
import java.util.*;

/**
 * Stable logical state declaration. No physical replica, owner or storage location is part of its
 * identity.
 */
public record StateDescriptor(
    Identity nodeId,
    String stateName,
    Kind kind,
    EventContract.KeySemantics keySemantics,
    ValueType valueSchema,
    ValueType mapKeySchema,
    ValueType namespaceSchema,
    Identity codecId,
    Revision stateFormatVersion,
    CleanupPolicy cleanupPolicy,
    ResourceLimit resourceLimit) {
  public StateDescriptor {
    Objects.requireNonNull(nodeId);
    new Identity(stateName);
    Objects.requireNonNull(kind);
    Objects.requireNonNull(keySemantics);
    Objects.requireNonNull(valueSchema);
    if ((kind == Kind.MAP) != (mapKeySchema != null))
      throw new IllegalArgumentException("map state alone requires map key schema");
    Objects.requireNonNull(codecId);
    Objects.requireNonNull(stateFormatVersion);
    Objects.requireNonNull(cleanupPolicy);
    Objects.requireNonNull(resourceLimit);
  }

  public enum Kind {
    VALUE,
    MAP,
    LIST
  }

  public enum Expiry {
    NONE,
    EVENT_TIME,
    PROCESSING_TIME
  }

  /** Business TTL only; recovery materials have a different, host-owned retention obligation. */
  public record CleanupPolicy(Expiry expiry, Duration ttl) {
    public CleanupPolicy {
      Objects.requireNonNull(expiry);
      if (expiry == Expiry.NONE ? ttl != null : ttl == null || ttl.isZero() || ttl.isNegative())
        throw new IllegalArgumentException(
            "explicit positive TTL required only with an expiry domain");
    }

    public static CleanupPolicy retained() {
      return new CleanupPolicy(Expiry.NONE, null);
    }
  }

  /** Per logical key/namespace, checked by the host; this declaration does not allocate memory. */
  public record ResourceLimit(long maximumBytes, long maximumEntries) {
    public ResourceLimit {
      if (maximumBytes < 1 || maximumEntries < 1)
        throw new IllegalArgumentException("positive state bounds required");
    }
  }
}
