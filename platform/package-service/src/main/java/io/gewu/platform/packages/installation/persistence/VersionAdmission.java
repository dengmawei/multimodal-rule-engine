package io.gewu.platform.packages.installation.persistence;

import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.installation.domain.*;

/** 调用方已按材料、目录顺序持锁。当前读防止等待审核事务后仍以旧快照放行。 */
public final class VersionAdmission {
  private VersionAdmission() {}

  public static void requireEvidence(InstallationMapper catalog, Installation row) {
    var attempt = catalog.attempt(row.scope(), row.operationId(), row.attemptId());
    if (attempt == null || !"SUCCEEDED".equals(attempt.outcome()) || !attempt.resourcesReleased()
        || !row.digest().equals(attempt.digest()) || !row.binding().equals(attempt.binding())
        || !row.manifestJson().equals(attempt.manifestJson()) || !row.reportJson().equals(attempt.reportJson())
        || attempt.inventoryDigest() == null)
      throw new AdmissionException("VERSION_VALIDATION_EVIDENCE_MISMATCH", 409);
  }

  public static void requireListed(InstallationMapper catalog, Installation row, Manifest manifest) {
    if (!VersionDecision.managed(manifest)) return;
    if (!VersionDecision.matches(manifest) || !"LIST".equals(catalog.lockListing(row.scope(), row)))
      throw new AdmissionException("VERSION_NOT_LISTED", 409);
    requireEvidence(catalog, row);
  }
}
