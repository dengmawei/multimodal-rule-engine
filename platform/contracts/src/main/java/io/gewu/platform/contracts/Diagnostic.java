package io.gewu.platform.contracts;

public record Diagnostic(
    String code,
    Severity severity,
    Phase phase,
    Location location,
    String message,
    String causeRef,
    boolean retryable,
    Identity operationId) {
  public enum Severity {
    ERROR,
    WARNING,
    INFO
  }

  public enum Phase {
    CONTRACT,
    STATIC_INSTALL,
    CONTROLLED_LOAD,
    PAGE,
    PLANNING,
    DEPLOYMENT,
    RECOVERY
  }

  public record Location(PackagePath packagePath, String jsonPointer, String entryClass) {
    public Location {
      if (jsonPointer != null && !jsonPointer.isEmpty()) {
        if (jsonPointer.charAt(0) != '/') {
          throw new IllegalArgumentException("invalid JSON Pointer");
        }
        // Linear validation: diagnostics must remain safe even for long, hostile property names.
        for (int i = 1; i < jsonPointer.length(); i++) {
          if (jsonPointer.charAt(i) == '~') {
            if (++i == jsonPointer.length()
                || (jsonPointer.charAt(i) != '0' && jsonPointer.charAt(i) != '1')) {
              throw new IllegalArgumentException("invalid JSON Pointer escape");
            }
          }
        }
      }
    }
  }

  public Diagnostic {
    Checks.token(code, "diagnostic code");
    Checks.required(severity, "severity");
    Checks.required(phase, "phase");
    Checks.required(location, "location");
    Checks.text(message, "message");
    if (causeRef != null) Checks.text(causeRef, "causeRef");
  }
}
