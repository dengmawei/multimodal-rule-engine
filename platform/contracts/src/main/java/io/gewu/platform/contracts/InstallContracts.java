package io.gewu.platform.contracts;

import java.util.*;

/**
 * Transport descriptions only: no installation coordinator, state transition algorithm or
 * persistence.
 */
public final class InstallContracts {
  private InstallContracts() {}

  public enum PackageState {
    UPLOADED,
    VALIDATING,
    AVAILABLE,
    REJECTED,
    DISABLED,
    REMOVING,
    REMOVED
  }

  public enum CheckStatus {
    PASS,
    FAIL,
    NOT_APPLICABLE,
    NOT_VERIFIED
  }

  public enum OperationStatus {
    ACCEPTED,
    RUNNING,
    SUCCEEDED,
    FAILED
  }

  public record UploadRequest(
      RequestIdentity identity, PackageDigest expectedDigest, Long expectedSize) {
    public UploadRequest {
      Checks.required(identity, "identity");
      if (expectedSize != null && expectedSize < 0)
        throw new IllegalArgumentException("negative size");
    }
  }

  public record UploadAccepted(Identity spaceId, Identity uploadId, Identity operationId) {
    public UploadAccepted {
      Checks.required(spaceId, "space");
      Checks.required(uploadId, "upload");
      Checks.required(operationId, "operation");
    }
  }

  public record OperationQuery(Identity spaceId, Identity operationId) {
    public OperationQuery {
      Checks.required(spaceId, "space");
      Checks.required(operationId, "operation");
    }
  }

  public record CheckResult(String checkId, CheckStatus status, List<Diagnostic> diagnostics) {
    public CheckResult {
      Checks.token(checkId, "checkId");
      Checks.required(status, "status");
      diagnostics = List.copyOf(Checks.required(diagnostics, "diagnostics"));
    }
  }

  public record InstallReport(
      Identity reportId,
      PackageDigest packageDigest,
      String profile,
      String validationEnvironment,
      List<CheckResult> checks) {
    public InstallReport {
      Checks.required(reportId, "report");
      Checks.required(packageDigest, "digest");
      Checks.token(profile, "profile");
      Checks.text(validationEnvironment, "environment");
      checks = List.copyOf(Checks.required(checks, "checks"));
    }
  }

  public record OperationSnapshot(
      Identity spaceId,
      Identity operationId,
      Identity uploadId,
      OperationStatus status,
      PackageDigest packageDigest,
      PackageState packageState,
      Revision catalogGeneration,
      List<Diagnostic> diagnostics) {
    public OperationSnapshot {
      Checks.required(spaceId, "space");
      Checks.required(operationId, "operation");
      Checks.required(uploadId, "upload");
      Checks.required(status, "status");
      diagnostics = List.copyOf(Checks.required(diagnostics, "diagnostics"));
      if (packageState != null && packageDigest == null)
        throw new IllegalArgumentException("catalog state requires digest");
      if ((packageState == PackageState.AVAILABLE
              || packageState == PackageState.DISABLED
              || packageState == PackageState.REMOVING
              || packageState == PackageState.REMOVED)
          && catalogGeneration == null)
        throw new IllegalArgumentException("registered state requires generation");
    }
  }
}
