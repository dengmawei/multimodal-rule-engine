package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Diagnostic;
import java.util.*;

/** Node validation result; success cannot contradict its structured diagnostics. */
public record ValidationResult(List<Diagnostic> diagnostics) {
  public ValidationResult {
    diagnostics = List.copyOf(Objects.requireNonNull(diagnostics));
  }

  public boolean valid() {
    return diagnostics.stream().noneMatch(d -> d.severity() == Diagnostic.Severity.ERROR);
  }
}
