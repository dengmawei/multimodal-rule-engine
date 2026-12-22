package io.gewu.platform.packages.installation.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.util.*;

/** Adjudicates host observations, not remotely supplied claims. Does not write catalog state. */
public final class RegistrationEvidence {
  private RegistrationEvidence() {}

  public static Registration checked(
      Installation row,
      String host,
      ValidationBinding binding,
      StaticValidationResult statics,
      Manifest manifest,
      VerificationRequest request,
      ProcessSupervisor.Observation observation) {
    require(row.state() == PackageState.VALIDATING, "INSTALLATION_NOT_VALIDATING");
    require(
        row.ownerHostId().equals(host) && row.binding().equals(binding),
        "VALIDATION_BINDING_MISMATCH");
    require(
        statics.staticChecksPassed() && row.sourceOperationId().equals(statics.sourceIdentity()),
        "STATIC_EVIDENCE_REQUIRED");
    var report = statics.report();
    var inventory = statics.inventory();
    require(
        inventory != null
            && manifest.equals(inventory.manifest())
            && report.packageDigest().equals(inventory.packageDigest()),
        "RESOURCE_INDEX_REQUIRED");
    require(
        ValidationProfile.ID.equals(inventory.profileId())
            && PackageDigest.ofBytes(
                    (VerificationRequest.PROFILE_ID
                            + "|"
                            + inventory.profileId()
                            + "|"
                            + inventory.profileDescription())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .equals(binding.profileDigest()),
        "RESOURCE_INDEX_PROFILE_MISMATCH");
    require(
        report.packageDigest().value().equals(row.digest())
            && ValidationProfile.ID.equals(report.profile()),
        "STATIC_REPORT_BINDING");
    var byId = new HashMap<String, CheckResult>();
    for (var check : report.checks()) {
      require(byId.putIfAbsent(check.checkId(), check) == null, "DUPLICATE_CHECK");
      require(
          check.status() != CheckStatus.FAIL
              && check.diagnostics().stream()
                  .noneMatch(d -> d.severity() == Diagnostic.Severity.ERROR),
          "STATIC_CHECK_FAILED");
    }
    for (String required :
        List.of(
            "integrity",
            "archive",
            "manifest",
            "structure",
            "definition.identity",
            "schema",
            "capabilities",
            "java.metadata",
            "cleanup"))
      require(
          byId.containsKey(required) && byId.get(required).status() == CheckStatus.PASS,
          "STATIC_CHECK_NOT_PASSED");
    require(
        request.attemptId().value().equals(row.attemptId())
            && request.spaceId().value().equals(row.spaceId())
            && request.packageDigest().value().equals(row.digest())
            && request.sdkDigest().equals(binding.sdkDigest())
            && request.validationProfileDigest().equals(binding.profileDigest()),
        "ENTRY_REQUEST_BINDING");
    require(
        request.plannerClass().equals(manifest.backend().plannerClass())
            && request.factoryClass().equals(manifest.backend().factoryClass())
            && Objects.equals(request.sampling(), VerificationRequest.SamplingBinding.from(manifest))
            && request.extensions().equals(VerificationRequest.extensions(manifest.backend())),
        "ENTRY_MANIFEST_BINDING");
    require(
        observation.successful() && observation.pid() > 0,
        "SUCCESSFUL_PROCESS_TERMINATION_REQUIRED");
    var result = observation.result();
    require(result.constructedEntries() == 2 + request.extensions().size(), "ENTRY_CONSTRUCTION_COUNT");
    require(
        result.attemptId().equals(request.attemptId())
            && result.spaceId().equals(request.spaceId())
            && result.packageDigest().equals(request.packageDigest())
            && result.sdkDigest().equals(request.sdkDigest())
            && result.validationProfileDigest().equals(request.validationProfileDigest()),
        "ENTRY_RESULT_BINDING");
    var checks = new ArrayList<>(report.checks());
    // Preserve T03's historical NOT_VERIFIED facts. A separate entry-stage check adds new evidence.
    require(!byId.containsKey("entry.controlled-load"), "UNEXPECTED_STATIC_CHECK");
    checks.add(new CheckResult("entry.controlled-load", CheckStatus.PASS, List.of()));
    for (String deferred : result.unverified().stream().sorted().toList()) {
      var diagnostic =
          new Diagnostic(
              "ENTRY_SCOPE_LIMIT",
              Diagnostic.Severity.INFO,
              Diagnostic.Phase.CONTROLLED_LOAD,
              new Diagnostic.Location(null, null, null),
              deferred,
              null,
              false,
              null);
      checks.add(
          new CheckResult(
              "entry.deferred-" + checks.size(), CheckStatus.NOT_VERIFIED, List.of(diagnostic)));
    }
    var combined =
        new InstallReport(
            report.reportId(),
            report.packageDigest(),
            "wp01-registration-1",
            report.validationEnvironment()
                + "; entryJava="
                + result.javaRuntime()
                + "; process=COMPLETED; constructed=" + result.constructedEntries()
                + "; loaderClosed=true; remainingThreads=0",
            checks);
    return new Registration(
        row.operationId(),
        row.sourceOperationId(),
        row.spaceId(),
        row.attemptId(),
        host,
        binding,
        combined,
        manifest,
        inventory);
  }

  private static void require(boolean valid, String code) {
    if (!valid) throw new IllegalArgumentException(code);
  }
}
