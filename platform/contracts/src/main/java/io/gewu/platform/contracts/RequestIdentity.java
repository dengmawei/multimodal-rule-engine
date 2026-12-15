package io.gewu.platform.contracts;

/**
 * Caller-supplied correlation only. Server authentication/authorization and durable idempotence are
 * T02.
 */
public record RequestIdentity(
    Identity spaceId, Identity actorId, String action, Identity requestId) {
  public RequestIdentity {
    Checks.required(spaceId, "spaceId");
    Checks.required(actorId, "actorId");
    Checks.token(action, "action");
    Checks.required(requestId, "requestId");
  }
}
