package io.gewu.platform.packages.validation.archive;

import io.gewu.platform.packages.validation.*;

public final class Budget {
  public final ValidationProfile profile;
  private long expanded;
  private int entries;

  public Budget(ValidationProfile profile) {
    this.profile = profile;
  }

  public void entries(int count) {
    if (count < 0 || count > profile.entries() - entries)
      throw ValidationFailure.of("ENTRY_LIMIT", null, "Aggregate archive entry budget exceeded");
    entries += count;
  }

  public void bytes(int count) {
    if (count > profile.expandedBytes() - expanded)
      throw ValidationFailure.of("EXPANDED_LIMIT", null, "Aggregate expanded bytes exceeded");
    expanded += count;
  }
}
