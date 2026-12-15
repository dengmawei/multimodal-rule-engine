package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;

public final class ValidationFailure extends RuntimeException {
  private final Diagnostic diagnostic;

  private ValidationFailure(Diagnostic diagnostic) {
    super(diagnostic.message());
    this.diagnostic = diagnostic;
  }

  public Diagnostic diagnostic() {
    return diagnostic;
  }

  public static ValidationFailure of(String code, String path, String message) {
    return at(code, path, null, message);
  }

  public static ValidationFailure at(String code, String path, String pointer, String message) {
    return new ValidationFailure(
        new Diagnostic(
            code,
            Diagnostic.Severity.ERROR,
            Diagnostic.Phase.STATIC_INSTALL,
            new Diagnostic.Location(path == null ? null : new PackagePath(path), pointer, null),
            message,
            null,
            false,
            null));
  }
}
