package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.installation.application.RegistrationEvidence;
import io.gewu.platform.packages.installation.application.RejectionEvidence;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class RejectionEvidenceTest {
  final RegistrationEvidenceTest f = new RegistrationEvidenceTest();

  @Test
  void registrationConflictPreservesSuccessfulEntryFacts() {
    var registration =
        RegistrationEvidence.checked(
            f.row,
            "host",
            f.binding,
            f.statics("", CheckStatus.PASS),
            f.manifest,
            f.request("attempt"),
            f.observation("attempt", ProcessSupervisor.State.COMPLETED, true));
    var rejected = RejectionEvidence.packageIdentityConflict(registration);
    assertEquals("PACKAGE_VERSION_CONFLICT", rejected.code());
    assertEquals(registration.attemptId(), rejected.attemptId());
    assertEquals(registration.binding(), rejected.binding());
    assertTrue(rejected.report().checks().containsAll(registration.report().checks()));
    assertEquals(
        1, rejected.report().checks().stream().filter(c -> c.status() == CheckStatus.FAIL).count());
    var conflict = rejected.report().checks().get(rejected.report().checks().size() - 1);
    assertEquals("registration.package-identity", conflict.checkId());
    assertEquals("/packageVersion", conflict.diagnostics().get(0).location().jsonPointer());
    assertFalse(conflict.diagnostics().get(0).retryable());
  }

  @Test
  void staticFailureIsBoundButMissingDigestIsNotInvented() {
    var failure = f.statics("schema", CheckStatus.FAIL);
    var rejected = RejectionEvidence.staticFailure(f.row, "host", f.binding, failure);
    assertEquals("STATIC_CHECKS_FAILED", rejected.code());
    assertEquals(failure.report(), rejected.report());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RejectionEvidence.staticFailure(
                f.row, "host", f.binding, f.statics("", CheckStatus.PASS)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RejectionEvidence.staticFailure(
                f.row,
                "host",
                f.binding,
                new StaticValidationResult("source", null, List.of(), List.of(), true)));
    assertThrows(
        IllegalArgumentException.class,
        () -> RejectionEvidence.staticFailure(f.row, "other-host", f.binding, failure));
  }

  @Test
  void unknownOrLiveProcessCannotBeFinalizedAsRejected() {
    for (var state : List.of(ProcessSupervisor.State.RUNNING, ProcessSupervisor.State.UNKNOWN))
      assertThrows(
          IllegalArgumentException.class,
          () ->
              RejectionEvidence.entryFailure(
                  f.row,
                  "host",
                  f.binding,
                  f.statics("", CheckStatus.PASS),
                  f.request("attempt"),
                  f.observation("attempt", state, false)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RejectionEvidence.entryFailure(
                f.row,
                "host",
                f.binding,
                f.statics("", CheckStatus.PASS),
                f.request("attempt"),
                f.observation("attempt", ProcessSupervisor.State.COMPLETED, true)));
    var rejected =
        RejectionEvidence.entryFailure(
            f.row,
            "host",
            f.binding,
            f.statics("", CheckStatus.PASS),
            f.request("attempt"),
            f.observation("attempt", ProcessSupervisor.State.TERMINATED_UNCONFIRMED, true));
    assertEquals("ENTRY_TERMINATED_UNCONFIRMED", rejected.code());
    assertTrue(
        rejected.report().checks().stream()
            .anyMatch(
                c ->
                    c.checkId().equals("entry.controlled-load") && c.status() == CheckStatus.FAIL));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RejectionEvidence.entryFailure(
                f.row,
                "host",
                f.binding,
                f.statics("", CheckStatus.PASS),
                f.request("old-attempt"),
                f.observation("attempt", ProcessSupervisor.State.TIMED_OUT, true)));
  }

  @Test
  void completedFailedEntryKeepsChildFailureReason() {
    var child =
        new VerificationResult(
            new Identity("attempt"),
            new Identity(f.scope.spaceId()),
            f.digest,
            f.digest,
            f.profileDigest,
            VerificationResult.Status.FAIL,
            "CONSTRUCTOR_FAILED",
            0,
            true,
            0,
            "17",
            java.util.Set.of());
    var rejection =
        RejectionEvidence.entryFailure(
            f.row,
            "host",
            f.binding,
            f.statics("", CheckStatus.PASS),
            f.request("attempt"),
            new ProcessSupervisor.Observation(ProcessSupervisor.State.COMPLETED, 42, true, child));
    assertEquals("ENTRY_CHECK_FAILED", rejection.code());
    assertTrue(
        rejection.report().checks().stream()
            .flatMap(c -> c.diagnostics().stream())
            .anyMatch(d -> d.message().contains("CONSTRUCTOR_FAILED")));
  }
}
