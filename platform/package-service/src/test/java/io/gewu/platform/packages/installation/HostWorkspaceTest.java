package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.installation.domain.InstallationAttempt;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostWorkspaceTest {
  @TempDir Path temp;
  final RegistrationEvidenceTest f = new RegistrationEvidenceTest();

  @Test
  void physicalWorkspaceFingerprintIsStableAndCannotBeRecreatedByReusingNames() throws Exception {
    Path one = Files.createDirectory(temp.resolve("one"));
    Path two = Files.createDirectory(temp.resolve("two"));
    var first = new HostWorkspace(one, "host", "workspace");
    assertEquals(first.fingerprint(), new HostWorkspace(one, "host", "workspace").fingerprint());
    assertNotEquals(first.fingerprint(), new HostWorkspace(two, "host", "workspace").fingerprint());
    Files.delete(one.resolve("workspace.instance"));
    assertThrows(IOException.class, () -> new HostWorkspace(one, "host", "workspace"));
  }

  InstallationAttempt attempt(String phase) {
    boolean terminal = phase.equals("TERMINATED") || phase.equals("CLEANED");
    return new InstallationAttempt(
        "install",
        "attempt",
        f.scope.tenantId(),
        f.scope.orgId(),
        f.scope.spaceId(),
        "actor",
        "host",
        "workspace",
        InstallationAttempt.directoryKey("install", "attempt"),
        f.digest.value(),
        f.profileDigest.value(),
        f.digest.value(),
        f.digest.value(),
        "use",
        phase,
        terminal ? "REJECTED" : "ACTIVE",
        terminal ? "retained-report" : null,
        null,
        null,
        terminal ? "STATIC_CHECKS_FAILED" : null,
        phase.equals("CLEANED"));
  }

  @Test
  void sameWorkspaceCanReopenButOtherIdentityCannotAdoptIt() throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    try (var lease = host.acquire(attempt("PREPARING"))) {
      assertEquals(temp.resolve(attempt("PREPARING").directoryKey()), lease.directory());
      Files.writeString(lease.scratch().resolve("retained.bin"), "pending material");
      assertEquals(
          "ATTEMPT_BUSY",
          assertThrows(
                  IOException.class,
                  () -> new HostWorkspace(temp, "host", "workspace").acquire(attempt("PREPARING")))
              .getMessage());
    }
    assertEquals(
        "HOST_WORKSPACE_IDENTITY_MISMATCH",
        assertThrows(IOException.class, () -> new HostWorkspace(temp, "another-host", "workspace"))
            .getMessage());
    assertEquals(
        "HOST_WORKSPACE_IDENTITY_MISMATCH",
        assertThrows(IOException.class, () -> new HostWorkspace(temp, "host", "other-workspace"))
            .getMessage());
    try (var lease = new HostWorkspace(temp, "host", "workspace").acquire(attempt("STARTING"))) {
      assertEquals("pending material", Files.readString(lease.scratch().resolve("retained.bin")));
      assertEquals(
          "ATTEMPT_NOT_TERMINAL",
          assertThrows(IOException.class, () -> lease.cleanup(attempt("STARTING"))).getMessage());
    }
  }

  @Test
  void cleanupAuthorizationRequiresTerminalHistoryAndExitThenSurvivesPartialDelete() throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    var terminal = new io.gewu.platform.verifier.ProcessSupervisor.Observation(
        io.gewu.platform.verifier.ProcessSupervisor.State.LAUNCH_FAILED, 0, true, null);
    var running = new io.gewu.platform.verifier.ProcessSupervisor.Observation(
        io.gewu.platform.verifier.ProcessSupervisor.State.RUNNING, 1, false, null);
    try (var lease = host.acquire(attempt("PREPARING"))) {
      Files.createDirectory(lease.processDirectory());
      Files.writeString(lease.processDirectory().resolve("request.bin"), "fixture, not a process");
      assertThrows(IOException.class, () -> lease.authorizeProcessCleanup(attempt("STARTING"), terminal));
      assertThrows(IOException.class, () -> lease.authorizeProcessCleanup(attempt("TERMINATED"), running));
      assertFalse(lease.processCleanupAuthorized(attempt("TERMINATED")));
      lease.authorizeProcessCleanup(attempt("TERMINATED"), terminal);
      Files.delete(lease.processDirectory().resolve("request.bin"));
      Files.writeString(lease.processDirectory().resolve("remaining.bin"), "partially deleted tree");
    }
    try (var lease = new HostWorkspace(temp, "host", "workspace").acquire(attempt("TERMINATED"))) {
      assertTrue(lease.processCleanupAuthorized(attempt("TERMINATED")));
      lease.cleanup(attempt("TERMINATED"));
      assertFalse(Files.exists(lease.directory()));
    }
  }

  @Test
  void cleanupRequiresTerminalHistoryAndNoLiveProcessEvidenceAndKeepsLockIdentity()
      throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    Path owned;
    try (var lease = host.acquire(attempt("PREPARING"))) {
      owned = lease.directory();
      Files.writeString(lease.scratch().resolve("pending.bin"), "data");
      Files.createDirectory(lease.processDirectory());
      Files.writeString(lease.processDirectory().resolve("request.bin"), "host process evidence");
      assertEquals(
          "PROCESS_EVIDENCE_STILL_PRESENT",
          assertThrows(IOException.class, () -> lease.cleanup(attempt("TERMINATED"))).getMessage());
      // Test owns this non-executable fixture. Real coordination must use T04 Session.close.
      Files.delete(lease.processDirectory().resolve("request.bin"));
      Files.delete(lease.processDirectory());
      lease.cleanup(attempt("TERMINATED"));
      assertFalse(Files.exists(owned));
      assertEquals(
          "ATTEMPT_BUSY",
          assertThrows(IOException.class, () -> host.acquire(attempt("TERMINATED"))).getMessage());
    }
    // Crash after files removed, before the database cleanup acknowledgement: retry is harmless.
    try (var lease = host.acquire(attempt("TERMINATED"))) {
      lease.cleanup(attempt("TERMINATED"));
    }
    assertFalse(Files.exists(owned));
    Files.createDirectory(owned);
    Files.writeString(owned.resolve("unclaimed.bin"), "preserve");
    assertEquals(
        "ATTEMPT_WORKSPACE_IDENTITY_MISMATCH",
        assertThrows(IOException.class, () -> host.acquire(attempt("TERMINATED"))).getMessage());
    assertEquals("preserve", Files.readString(owned.resolve("unclaimed.bin")));
    assertEquals(
        "ATTEMPT_ALREADY_RELEASED",
        assertThrows(IOException.class, () -> host.acquire(attempt("CLEANED"))).getMessage());
  }

  @Test
  void missingStartedDirectoryOrForeignMarkerIsNotRecreatedOrOverwritten() throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    assertEquals(
        "ATTEMPT_WORKSPACE_MISSING",
        assertThrows(IOException.class, () -> host.acquire(attempt("RUNNING"))).getMessage());
    Path owned;
    try (var lease = host.acquire(attempt("PREPARING"))) {
      owned = lease.directory();
    }
    Path marker = owned.resolve("owner.binding");
    Files.writeString(marker, "wrong ownership");
    assertEquals(
        "ATTEMPT_WORKSPACE_IDENTITY_MISMATCH",
        assertThrows(IOException.class, () -> host.acquire(attempt("PREPARING"))).getMessage());
    assertEquals("wrong ownership", Files.readString(marker));
  }

  @Test
  void unrelatedDirectoryIsNeverAdoptedAsPlatformWorkspace() throws Exception {
    Files.writeString(temp.resolve("unrelated.txt"), "keep");
    assertEquals(
        "HOST_WORKSPACE_NOT_EMPTY",
        assertThrows(IOException.class, () -> new HostWorkspace(temp, "host", "workspace"))
            .getMessage());
    assertEquals("keep", Files.readString(temp.resolve("unrelated.txt")));
  }

  @Test
  void crashAfterMarkerRemovalCanFinishOnlyAnEmptyTerminalDirectory() throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    Path owned;
    try (var lease = host.acquire(attempt("PREPARING"))) {
      owned = lease.directory();
      Files.delete(lease.scratch());
    }
    Files.delete(owned.resolve("owner.binding"));
    try (var lease = host.acquire(attempt("TERMINATED"))) {
      lease.cleanup(attempt("TERMINATED"));
    }
    assertFalse(Files.exists(owned));
  }

  @Test
  void aSeparateJvmCannotAcquireTheSameAttemptUntilTheLeaseIsClosed() throws Exception {
    var host = new HostWorkspace(temp, "host", "workspace");
    try (var lease = host.acquire(attempt("PREPARING"))) {
      assertEquals(3, probe());
    }
    assertEquals(0, probe());
  }

  int probe() throws Exception {
    Path javaExecutable =
        io.gewu.platform.verifier.RuntimeLayout.currentExplodedOrPlainJars().javaExecutable();
    var builder =
        new ProcessBuilder(
                javaExecutable.toString(),
                "-cp",
                System.getProperty(
                    "surefire.test.class.path", System.getProperty("java.class.path")),
                LockProbe.class.getName(),
                temp.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD);
    String systemRoot = builder.environment().get("SystemRoot"),
        windir = builder.environment().get("WINDIR");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
    if (windir != null) builder.environment().put("WINDIR", windir);
    var child = builder.start();
    try {
      assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
      return child.exitValue();
    } finally {
      if (child.isAlive()) {
        child.destroyForcibly();
        child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    }
  }

  public static final class LockProbe {
    public static void main(String[] args) throws Exception {
      var f = new HostWorkspaceTest();
      int exit;
      try (var lease =
          new HostWorkspace(Path.of(args[0]), "host", "workspace")
              .acquire(f.attempt("PREPARING"))) {
        exit = 0;
      } catch (IOException e) {
        exit = e.getMessage().equals("ATTEMPT_BUSY") ? 3 : 4;
      }
      System.exit(exit);
    }
  }
}
