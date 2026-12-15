package io.gewu.platform.json;

import io.gewu.platform.contracts.Diagnostic;

/** Structured boundary error, with an RFC 6901 pointer and no submitted payload in the message. */
public final class WireException extends IllegalArgumentException {
  private final Diagnostic diagnostic;

  public WireException(String pointer, String message) {
    this(pointer, "WIRE_INVALID", message);
  }

  public WireException(String pointer, String code, String message) {
    super(message);
    diagnostic =
        new Diagnostic(
            code,
            Diagnostic.Severity.ERROR,
            Diagnostic.Phase.CONTRACT,
            new Diagnostic.Location(null, pointer, null),
            message,
            null,
            false,
            null);
  }

  public Diagnostic diagnostic() {
    return diagnostic;
  }
}
