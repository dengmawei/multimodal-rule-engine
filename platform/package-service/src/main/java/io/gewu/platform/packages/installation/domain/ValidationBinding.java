package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.PackageDigest;
import java.util.Objects;

/** Frozen host-selected validation inputs, not client-provided permission or proof of success. */
public record ValidationBinding(
    PackageDigest profileDigest, PackageDigest sdkDigest, PackageDigest trustPolicyDigest) {
  public ValidationBinding {
    Objects.requireNonNull(profileDigest);
    Objects.requireNonNull(sdkDigest);
    Objects.requireNonNull(trustPolicyDigest);
  }
}
