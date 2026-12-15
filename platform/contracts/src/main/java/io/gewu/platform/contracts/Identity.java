package io.gewu.platform.contracts;

/**
 * Opaque local identity. Scope is carried explicitly by its owning request/record; never an
 * authorization.
 */
public record Identity(String value) {
  public Identity {
    Checks.token(value, "identity");
  }
}
