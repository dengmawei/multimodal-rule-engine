package io.gewu.platform.contracts;

import java.time.Instant;

/**
 * No release flag: expiry does not prove real-use termination. Holder lifecycle is maintained by
 * host services, not by this public value descriptor.
 */
public record PackageReference(
    Identity refId,
    Identity spaceId,
    PackageDigest packageDigest,
    Purpose purpose,
    String holderType,
    Identity holderId,
    Revision catalogGeneration,
    Instant authorizationExpiresAt) {
  public enum Purpose {
    VALIDATION,
    LOADER_USE,
    PAGE_PREVIEW,
    RESOURCE_READ,
    GRAPH,
    PLAN,
    RUN,
    RECOVERY,
    DELIVERY;

    public boolean persistent() {
      return ordinal() >= GRAPH.ordinal();
    }
  }

  public PackageReference {
    Checks.required(refId, "refId");
    Checks.required(spaceId, "spaceId");
    Checks.required(packageDigest, "digest");
    Checks.required(purpose, "purpose");
    Checks.token(holderType, "holderType");
    Checks.required(holderId, "holderId");
    Checks.required(catalogGeneration, "generation");
    if (purpose.persistent() && authorizationExpiresAt != null)
      throw new IllegalArgumentException("persistent reference cannot have automatic expiry");
    if (!purpose.persistent() && authorizationExpiresAt == null)
      throw new IllegalArgumentException("short-term reference needs authorization expiry");
  }
}
