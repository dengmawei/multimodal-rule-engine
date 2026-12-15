package io.gewu.platform.packages.installation.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.util.*;

/** No unknown/live process may be finalized, and no missing raw digest is fabricated. */
public final class RejectionEvidence {
  private RejectionEvidence() {}

  /** Caller owns the exclusive host lease and has not invoked entry start for this attempt. */
  public static Rejection beforeEntryCancellation(
      Installation row, InstallationAttempt history, StaticValidationResult statics) {
    require(
        row.state() == PackageState.VALIDATING
            && row.operationId().equals(history.operationId())
            && row.attemptId().equals(history.attemptId())
            && row.ownerHostId().equals(history.hostId())
            && row.binding().equals(history.binding())
            && history.outcome().equals("ACTIVE")
            && Set.of("PREPARING", "STARTING").contains(history.phase()),
        "ENTRY_NOT_STARTED_REQUIRED");
    return cancellation(row, statics, null);
  }

  public static Rejection afterEntryCancellation(
      Installation row,
      StaticValidationResult statics,
      VerificationRequest request,
      ProcessSupervisor.Observation process) {
    require(
        row.state() == PackageState.VALIDATING
            && row.attemptId().equals(request.attemptId().value())
            && row.spaceId().equals(request.spaceId().value())
            && row.digest().equals(request.packageDigest().value())
            && row.binding().sdkDigest().equals(request.sdkDigest())
            && row.binding().profileDigest().equals(request.validationProfileDigest()),
        "ENTRY_REQUEST_BINDING");
    require(
        process.terminationProven()
            && process.state() != ProcessSupervisor.State.UNKNOWN
            && process.state() != ProcessSupervisor.State.RUNNING,
        "PROCESS_TERMINATION_REQUIRED");
    if (process.result() != null) {
      var child = process.result();
      require(
          child.attemptId().equals(request.attemptId())
              && child.spaceId().equals(request.spaceId())
              && child.packageDigest().equals(request.packageDigest())
              && child.sdkDigest().equals(request.sdkDigest())
              && child.validationProfileDigest().equals(request.validationProfileDigest()),
          "ENTRY_RESULT_BINDING");
    }
    return cancellation(row, statics, process);
  }

  private static Rejection cancellation(
      Installation row, StaticValidationResult statics, ProcessSupervisor.Observation process) {
    var checks = new ArrayList<CheckResult>();
    if (statics != null) {
      base(row, row.ownerHostId(), row.binding(), statics);
      checks.addAll(statics.report().checks());
    } else checks.add(new CheckResult("static.evidence", CheckStatus.NOT_VERIFIED, List.of()));
    checks.add(
        new CheckResult(
            "entry.controlled-load",
            process == null
                ? CheckStatus.NOT_VERIFIED
                : process.successful() ? CheckStatus.PASS : CheckStatus.FAIL,
            List.of()));
    checks.add(new CheckResult("business.behavior", CheckStatus.NOT_VERIFIED, List.of()));
    checks.add(
        new CheckResult(
            "installation.cancel",
            CheckStatus.FAIL,
            List.of(
                new Diagnostic(
                    "INSTALL_CANCELLED",
                    Diagnostic.Severity.ERROR,
                    Diagnostic.Phase.CONTRACT,
                    new Diagnostic.Location(null, null, null),
                    "Installation cancelled; no catalog availability granted",
                    null,
                    false,
                    new Identity(row.operationId())))));
    var report =
        new InstallReport(
            new Identity(row.attemptId()),
            new PackageDigest(row.digest()),
            "wp01-registration-1",
            "host cancellation; entry="
                + (process == null ? "NOT_STARTED" : process.state().name()),
            checks);
    return result(row, row.ownerHostId(), row.binding(), report, "INSTALL_CANCELLED");
  }

  /** Called only after the authoritative registration transaction reports a version conflict. */
  public static Rejection packageIdentityConflict(Registration checked) {
    Objects.requireNonNull(checked);
    var diagnostic =
        new Diagnostic(
            "PACKAGE_VERSION_CONFLICT",
            Diagnostic.Severity.ERROR,
            Diagnostic.Phase.CONTRACT,
            new Diagnostic.Location(new PackagePath("manifest.json"), "/packageVersion", null),
            "This package identity and version are already bound to different content in this"
                + " space",
            null,
            false,
            new Identity(checked.operationId()));
    var checks = new ArrayList<>(checked.report().checks());
    checks.add(
        new CheckResult("registration.package-identity", CheckStatus.FAIL, List.of(diagnostic)));
    var report =
        new InstallReport(
            checked.report().reportId(),
            checked.report().packageDigest(),
            checked.report().profile(),
            checked.report().validationEnvironment(),
            checks);
    return new Rejection(
        checked.operationId(),
        checked.sourceOperationId(),
        checked.spaceId(),
        checked.attemptId(),
        checked.hostId(),
        checked.binding(),
        report,
        "PACKAGE_VERSION_CONFLICT");
  }

  public static Rejection staticFailure(
      Installation row, String host, ValidationBinding binding, StaticValidationResult statics) {
    base(row, host, binding, statics);
    require(
        statics.report().checks().stream().anyMatch(c -> c.status() == CheckStatus.FAIL),
        "STATIC_FAILURE_REQUIRED");
    return result(row, host, binding, statics.report(), "STATIC_CHECKS_FAILED");
  }

  public static Rejection entryFailure(
      Installation row,
      String host,
      ValidationBinding binding,
      StaticValidationResult statics,
      VerificationRequest request,
      ProcessSupervisor.Observation process) {
    base(row, host, binding, statics);
    require(statics.staticChecksPassed(), "STATIC_CHECKS_REQUIRED");
    require(
        row.attemptId().equals(request.attemptId().value())
            && row.spaceId().equals(request.spaceId().value())
            && row.digest().equals(request.packageDigest().value())
            && binding.sdkDigest().equals(request.sdkDigest())
            && binding.profileDigest().equals(request.validationProfileDigest()),
        "ENTRY_REQUEST_BINDING");
    require(
        process.terminationProven()
            && !process.successful()
            && process.state() != ProcessSupervisor.State.RUNNING
            && process.state() != ProcessSupervisor.State.UNKNOWN,
        "TERMINAL_FAILURE_REQUIRED");
    if (process.result() != null) {
      var child = process.result();
      require(
          child.attemptId().equals(request.attemptId())
              && child.spaceId().equals(request.spaceId())
              && child.packageDigest().equals(request.packageDigest())
              && child.sdkDigest().equals(request.sdkDigest())
              && child.validationProfileDigest().equals(request.validationProfileDigest()),
          "ENTRY_RESULT_BINDING");
    }
    String code =
        process.state() == ProcessSupervisor.State.COMPLETED
            ? "ENTRY_CHECK_FAILED"
            : "ENTRY_" + process.state().name();
    var checks = new ArrayList<>(statics.report().checks());
    var diagnostic =
        new Diagnostic(
            code,
            Diagnostic.Severity.ERROR,
            Diagnostic.Phase.CONTROLLED_LOAD,
            new Diagnostic.Location(null, null, null),
            "Entry process did not meet successful completion requirements"
                + (process.result() == null
                    ? "; child report unavailable"
                    : "; childCode=" + process.result().code()),
            null,
            false,
            new Identity(row.operationId()));
    checks.add(new CheckResult("entry.controlled-load", CheckStatus.FAIL, List.of(diagnostic)));
    var report =
        new InstallReport(
            statics.report().reportId(),
            statics.report().packageDigest(),
            "wp01-registration-1",
            statics.report().validationEnvironment() + "; entryProcess=" + process.state(),
            checks);
    return result(row, host, binding, report, code);
  }

  private static void base(
      Installation row, String host, ValidationBinding binding, StaticValidationResult statics) {
    require(
        row.state() == PackageState.VALIDATING
            && Objects.equals(row.ownerHostId(), host)
            && row.binding().equals(binding),
        "VALIDATION_BINDING_MISMATCH");
    require(
        statics.report() != null
            && row.sourceOperationId().equals(statics.sourceIdentity())
            && row.digest().equals(statics.report().packageDigest().value())
            && ValidationProfile.ID.equals(statics.report().profile()),
        "STATIC_REPORT_BINDING");
  }

  private static Rejection result(
      Installation row, String host, ValidationBinding binding, InstallReport report, String code) {
    return new Rejection(
        row.operationId(),
        row.sourceOperationId(),
        row.spaceId(),
        row.attemptId(),
        host,
        binding,
        report,
        code);
  }

  private static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }
}
