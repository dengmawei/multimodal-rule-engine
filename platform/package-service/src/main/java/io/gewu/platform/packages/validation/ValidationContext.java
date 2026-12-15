package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.Identity;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** tempParent must be an existing host-owned private directory, inaccessible to plugin writers. */
public record ValidationContext(Identity reportId, Path tempParent, BooleanSupplier cancelled) {
  public ValidationContext {
    Objects.requireNonNull(reportId);
    Objects.requireNonNull(tempParent);
    Objects.requireNonNull(cancelled);
  }

  public void checkCancelled() {
    if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
      throw ValidationFailure.of(
          "CANCELLED", null, "Validation cancelled; no installation responsibility completed");
  }
}
