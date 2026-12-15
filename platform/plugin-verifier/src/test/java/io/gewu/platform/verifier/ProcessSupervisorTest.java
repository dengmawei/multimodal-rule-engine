package io.gewu.platform.verifier;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessSupervisorTest {
  @TempDir Path root;

  @Test
  void failedOsLaunchHasExplicitNoProcessEvidenceInsteadOfPerpetualUnknown() throws Exception {
    var request = fixture("");
    Path invalidExecutable = root.resolve("not-java.exe");
    Files.writeString(invalidExecutable, "not an executable image");
    var base = RuntimeLayout.currentExplodedOrPlainJars();
    var supervisor =
        new ProcessSupervisor(
            new RuntimeLayout(invalidExecutable, base.verifier(), base.contracts(), base.sdk()));
    var result = supervisor.start(root, request, Duration.ofSeconds(5));
    assertEquals(ProcessSupervisor.State.LAUNCH_FAILED, result.state());
    assertTrue(result.terminationProven());
    assertFalse(result.successful());
    assertEquals(result, supervisor.start(root, request, Duration.ofSeconds(5)));
  }

  @Test
  void runtimeDisappearingBeforeLaunchLeavesRecoverableNoProcessEvidence() throws Exception {
    var request = fixture("");
    var base = RuntimeLayout.currentExplodedOrPlainJars();
    Path verifier = Files.createDirectory(root.resolve("transient-verifier"));
    var layout = new RuntimeLayout(base.javaExecutable(), verifier, base.contracts(), base.sdk());
    var supervisor = new ProcessSupervisor(layout);
    Files.delete(verifier);
    var result = supervisor.start(root, request, Duration.ofSeconds(5));
    assertEquals(ProcessSupervisor.State.LAUNCH_FAILED, result.state());
    assertTrue(result.terminationProven());
    Files.createDirectory(verifier);
    assertEquals(result, new ProcessSupervisor(layout).query(root));
    assertEquals(result, new ProcessSupervisor(layout).start(root, request, Duration.ofSeconds(5)));
    assertFalse(Files.exists(root.resolve("execute.gate")));
  }

  @Test
  void observedExitAndMatchingReportAreRequiredForPass() throws Exception {
    var request = fixture("");
    var supervisor = new ProcessSupervisor();
    supervisor.start(root, request, Duration.ofSeconds(10));
    var observation = await(supervisor);
    assertEquals(ProcessSupervisor.State.COMPLETED, observation.state());
    assertTrue(observation.terminationProven());
    assertTrue(observation.successful());
    assertEquals(VerificationResult.Status.PASS, observation.result().status());
    assertTrue(new ProcessSupervisor().query(root).successful());
    assertTrue(
        supervisor.cancel(root).successful(),
        "late cancellation must not overwrite a completed result");
  }

  @Test
  void cancellationSurvivesSupervisorReconstructionAndNeverBecomesPass() throws Exception {
    var request =
        fixture("while (true) { java.util.concurrent.locks.LockSupport.parkNanos(1000000); }");
    new ProcessSupervisor().start(root, request, Duration.ofSeconds(10));
    var restarted = new ProcessSupervisor();
    restarted.cancel(root);
    var result = await(restarted);
    assertEquals(ProcessSupervisor.State.CANCELLED, result.state());
    assertTrue(result.terminationProven());
    assertFalse(result.successful());
  }

  @Test
  void deadlineKillsInfiniteConstructorAndRetainsOriginalAttempt() throws Exception {
    var request =
        fixture("while (true) { java.util.concurrent.locks.LockSupport.parkNanos(1000000); }");
    var supervisor = new ProcessSupervisor();
    var first = supervisor.start(root, request, Duration.ofSeconds(2));
    var repeated = supervisor.start(root, request, Duration.ofSeconds(2));
    assertEquals(first.pid(), repeated.pid());
    var result = await(supervisor);
    assertEquals(ProcessSupervisor.State.TIMED_OUT, result.state());
    assertTrue(result.terminationProven());
    assertFalse(result.successful());
  }

  @Test
  void resultUnknownDoesNotLaunchAnotherChildOrClaimSuccessfulExit() throws Exception {
    var request = fixture("");
    new ProcessSupervisor().start(root, request, Duration.ofSeconds(5));
    Thread.sleep(500);
    var result = await(new ProcessSupervisor());
    assertEquals(ProcessSupervisor.State.TERMINATED_UNCONFIRMED, result.state());
    assertTrue(result.terminationProven());
    assertFalse(result.successful());
  }

  @Test
  void actualCoordinatorJvmCrashCanReattachAndCancelOriginalChild() throws Exception {
    var request =
        fixture("while (true) { java.util.concurrent.locks.LockSupport.parkNanos(1000000); }");
    Path control = root.resolve("coordinator-input.bin");
    VerificationWire.writeRequest(control, request);
    String tests =
        Path.of(
                SupervisorCrashFixture.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI())
            .toString();
    var builder =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            tests + java.io.File.pathSeparator + VerifierProcessTest.classpath(),
            SupervisorCrashFixture.class.getName(),
            control.toString(),
            root.toString());
    String systemRoot = builder.environment().get("SystemRoot");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
    var coordinator =
        builder
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      assertTrue(coordinator.waitFor(8, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(0, coordinator.exitValue());
    } finally {
      if (coordinator.isAlive()) coordinator.destroyForcibly();
    }
    var restarted = new ProcessSupervisor();
    var original = restarted.query(root);
    assertTrue(original.pid() > 0);
    restarted.cancel(root);
    var result = await(restarted);
    assertEquals(original.pid(), result.pid());
    assertTrue(result.terminationProven());
    assertEquals(ProcessSupervisor.State.CANCELLED, result.state());
  }

  VerificationRequest fixture(String code) throws Exception {
    var fixture = new VerifierProcessTest();
    fixture.root = root;
    return fixture.fixture(code, true);
  }

  ProcessSupervisor.Observation await(ProcessSupervisor supervisor) throws Exception {
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    ProcessSupervisor.Observation observation;
    do {
      observation = supervisor.query(root);
      if (observation.terminationProven()) return observation;
      Thread.sleep(30);
    } while (System.nanoTime() < until);
    supervisor.cancel(root);
    fail("process termination must be demonstrated");
    return observation;
  }
}
