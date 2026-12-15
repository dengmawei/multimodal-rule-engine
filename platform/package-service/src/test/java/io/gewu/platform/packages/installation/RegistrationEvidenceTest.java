package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.application.RegistrationEvidence;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.materials.PackageInventory;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Pure contract tests only: constructed observations are not external installation evidence. */
class RegistrationEvidenceTest {
  final Scope scope = new Scope("tenant", "org");
  final PackageDigest digest = PackageDigest.ofBytes(new byte[] {1});
  final PackageDigest profileDigest =
      PackageDigest.ofBytes(
          (VerificationRequest.PROFILE_ID
                  + "|"
                  + ValidationProfile.ID
                  + "|"
                  + ValidationProfile.defaults().description())
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
  final ValidationBinding binding = new ValidationBinding(profileDigest, digest, digest);
  final Installation row =
      new Installation(
          "install",
          "source",
          "upload",
          scope.tenantId(),
          scope.orgId(),
          scope.spaceId(),
          "actor",
          digest.value(),
          PackageState.VALIDATING,
          "attempt",
          "host",
          profileDigest.value(),
          digest.value(),
          digest.value(),
          "use",
          null,
          1,
          1,
          null,
          null,
          null);
  final Manifest manifest =
      new Manifest(
          "1.1-candidate",
          "test",
          "1",
          "test.operator",
          new PackagePath("definition.json"),
          new PackagePath("schema.json"),
          new Manifest.Compatibility(1, 1, 17, "wp01-candidate-1"),
          Set.of(),
          Set.of(),
          Map.of(),
          new Manifest.Backend(
              "java-plugin",
              new PackagePath("backend/operator.jar"),
              null,
              "test.Planner",
              "test.Factory"),
          new Manifest.Frontend("iframe", new PackagePath("frontend/index.html"), null, Set.of()),
          null,
          null,
          List.of(),
          Map.of());

  VerificationRequest request(String attempt) {
    return new VerificationRequest(
        new Identity(attempt),
        new Identity(scope.spaceId()),
        digest,
        digest,
        profileDigest,
        "test.Planner",
        "test.Factory",
        List.of(new VerificationRequest.Jar("library-0.jar", digest, 100)));
  }

  ProcessSupervisor.Observation observation(
      String attempt, ProcessSupervisor.State state, boolean terminated) {
    return new ProcessSupervisor.Observation(
        state,
        42,
        terminated,
        new VerificationResult(
            new Identity(attempt),
            new Identity(scope.spaceId()),
            digest,
            digest,
            profileDigest,
            VerificationResult.Status.PASS,
            "ENTRY_PASS",
            2,
            true,
            0,
            "17",
            Set.of("business-callbacks")));
  }

  StaticValidationResult statics(String replace, CheckStatus status) {
    var checks = new ArrayList<CheckResult>();
    for (String id :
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
      checks.add(new CheckResult(id, id.equals(replace) ? status : CheckStatus.PASS, List.of()));
    checks.add(new CheckResult("controlled-load", CheckStatus.NOT_VERIFIED, List.of()));
    checks.add(new CheckResult("definition.semantics", CheckStatus.NOT_VERIFIED, List.of()));
    return new StaticValidationResult(
        "source",
        new InstallReport(
            new Identity("static-report"),
            digest,
            ValidationProfile.ID,
            "unit-contract-only",
            checks),
        List.of(),
        List.of(),
        true,
        new PackageInventory(
            digest,
            ValidationProfile.ID,
            ValidationProfile.defaults().description(),
            manifest,
            List.of(
                    "manifest.json",
                    "definition.json",
                    "schema.json",
                    "backend/operator.jar",
                    "frontend/index.html")
                .stream()
                .map(path -> new PackageInventory.Entry(new PackagePath(path), 1, digest))
                .toList()));
  }

  Registration evidence(
      StaticValidationResult statics,
      VerificationRequest request,
      ProcessSupervisor.Observation process) {
    return RegistrationEvidence.checked(row, "host", binding, statics, manifest, request, process);
  }

  @Test
  void successfulCombinationPreservesStaticAndBusinessUnverifiedChecks() {
    var result =
        evidence(
            statics("", CheckStatus.PASS),
            request("attempt"),
            observation("attempt", ProcessSupervisor.State.COMPLETED, true));
    var report =
        new TransportJsonCodec()
            .read(new TransportJsonCodec().write(result.report()), InstallReport.class);
    assertTrue(
        report.checks().stream()
            .anyMatch(
                c ->
                    c.checkId().equals("controlled-load")
                        && c.status() == CheckStatus.NOT_VERIFIED));
    assertTrue(
        report.checks().stream()
            .anyMatch(
                c ->
                    c.checkId().equals("entry.controlled-load") && c.status() == CheckStatus.PASS));
    assertEquals(manifest, result.manifest());
    assertEquals("attempt", result.attemptId());
  }

  @Test
  void staticPassWithoutBoundInventoryCannotRegister() {
    var original = statics("", CheckStatus.PASS);
    var missing =
        new StaticValidationResult(
            original.sourceIdentity(),
            original.report(),
            original.diagnostics(),
            original.classFacts(),
            true);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            evidence(
                missing,
                request("attempt"),
                observation("attempt", ProcessSupervisor.State.COMPLETED, true)));
  }

  @Test
  void childPassWithoutObservedSuccessfulTerminationCannotPublish() {
    for (var state :
        List.of(
            ProcessSupervisor.State.RUNNING,
            ProcessSupervisor.State.TERMINATED_UNCONFIRMED,
            ProcessSupervisor.State.CANCELLED,
            ProcessSupervisor.State.TIMED_OUT,
            ProcessSupervisor.State.UNKNOWN))
      assertThrows(
          IllegalArgumentException.class,
          () ->
              evidence(
                  statics("", CheckStatus.PASS),
                  request("attempt"),
                  observation("attempt", state, true)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            evidence(
                statics("", CheckStatus.PASS),
                request("attempt"),
                observation("attempt", ProcessSupervisor.State.COMPLETED, false)));
  }

  @Test
  void staleAttemptWrongHostOrBindingCannotPublish() {
    var statics = statics("", CheckStatus.PASS);
    var pass = observation("attempt", ProcessSupervisor.State.COMPLETED, true);
    assertThrows(
        IllegalArgumentException.class, () -> evidence(statics, request("old-attempt"), pass));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            evidence(
                statics,
                request("attempt"),
                observation("old-attempt", ProcessSupervisor.State.COMPLETED, true)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RegistrationEvidence.checked(
                row, "another-host", binding, statics, manifest, request("attempt"), pass));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RegistrationEvidence.checked(
                row,
                "host",
                new ValidationBinding(digest, digest, PackageDigest.ofBytes(new byte[] {2})),
                statics,
                manifest,
                request("attempt"),
                pass));
  }

  @Test
  void criticalStaticChecksMustBeExplicitlyPassedAndSourceMustMatch() {
    for (var status :
        List.of(CheckStatus.FAIL, CheckStatus.NOT_VERIFIED, CheckStatus.NOT_APPLICABLE))
      assertThrows(
          IllegalArgumentException.class,
          () ->
              evidence(
                  statics("schema", status),
                  request("attempt"),
                  observation("attempt", ProcessSupervisor.State.COMPLETED, true)));
    var original = statics("", CheckStatus.PASS);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            evidence(
                new StaticValidationResult(
                    "other-source", original.report(), List.of(), List.of(), true),
                request("attempt"),
                observation("attempt", ProcessSupervisor.State.COMPLETED, true)));
    var duplicate = new ArrayList<>(original.report().checks());
    duplicate.add(duplicate.get(0));
    var report =
        new InstallReport(
            original.report().reportId(), digest, ValidationProfile.ID, "unit", duplicate);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            evidence(
                new StaticValidationResult("source", report, List.of(), List.of(), true),
                request("attempt"),
                observation("attempt", ProcessSupervisor.State.COMPLETED, true)));
  }
}
