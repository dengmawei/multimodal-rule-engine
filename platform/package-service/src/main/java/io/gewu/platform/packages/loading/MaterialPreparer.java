package io.gewu.platform.packages.loading;

import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Objects;

/**
 * Copies one protected source once; T03 validates that exact host-owned snapshot. No code loading.
 */
public final class MaterialPreparer {
  private final ValidationProfile profile;

  public MaterialPreparer(ValidationProfile profile) {
    this.profile = Objects.requireNonNull(profile);
  }

  public PreparedMaterial prepare(PackageMaterial source, ValidationContext context)
      throws IOException {
    Objects.requireNonNull(source);
    Objects.requireNonNull(context);
    if (source.expectedDigest() == null)
      throw new IllegalArgumentException("Exact package digest binding required");
    context.checkCancelled();
    Workspace owned = new Workspace(context.tempParent());
    try {
      var snapshot = new ArchiveReader().snapshot(source, owned, profile, context);
      if (!snapshot.digest().equals(source.expectedDigest()))
        throw ValidationFailure.of(
            "DIGEST_MISMATCH", null, "Prepared bytes differ from the bound package digest");
      var frozen =
          new PackageMaterial(
              source.sourceIdentity(),
              () -> Files.newInputStream(snapshot.path()),
              snapshot.digest());
      long checking = System.nanoTime();
      var result = new StaticPackageValidator(profile).validate(frozen, context);
      long validated = System.nanoTime();
      // Without a complete digest-bound report this is an observation, not a durable rejection.
      // Leave the original responsibility PREPARING so a later tick can retry or cancel it.
      if (result.report() == null) throw new IOException("STATIC_VALIDATION_INCOMPLETE");
      if (!result.staticChecksPassed()) throw new Rejected(result);
      context.checkCancelled();
      return new PreparedMaterial(owned, snapshot, result, profile, validated - checking);
    } catch (IOException | RuntimeException | Error failure) {
      try {
        owned.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  public static final class Rejected extends RuntimeException {
    private final StaticValidationResult result;

    Rejected(StaticValidationResult result) {
      super("STATIC_CHECKS_REJECTED_PREPARATION");
      this.result = result;
    }

    public StaticValidationResult result() {
      return result;
    }
  }
}
