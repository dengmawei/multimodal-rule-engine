package io.gewu.platform.packages.admission.domain;

import io.gewu.platform.contracts.Identity;

/**
 * Verified originating user plus optional authenticated transport service. Never parsed from JSON.
 */
public record AuditActor(String actorId, String serviceActor) {
  public AuditActor {
    new Identity(actorId);
    if (serviceActor != null) new Identity(serviceActor);
  }

  public static AuditActor user(String actor) {
    return new AuditActor(actor, null);
  }
}
