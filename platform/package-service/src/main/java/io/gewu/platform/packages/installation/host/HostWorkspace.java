package io.gewu.platform.packages.installation.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.installation.domain.InstallationAttempt;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Local host-owned evidence and OS locks. This is neither execution authority nor a sandbox. */
public final class HostWorkspace {
  private final Path root;
  private final String hostId, workspaceId;
  private final byte[] instance;
  private final PackageDigest fingerprint;

  /** Administrator supplies an existing private directory, initially empty or already bound. */
  public HostWorkspace(Path directory, String hostId, String workspaceId) throws IOException {
    new Identity(hostId);
    new Identity(workspaceId);
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory))
      throw new IOException("HOST_WORKSPACE_UNAVAILABLE");
    this.root = directory.toRealPath();
    this.hostId = hostId;
    this.workspaceId = workspaceId;
    try (var channel = channel(root.resolve("workspace.lock"));
        var lock = lock(channel, "HOST_WORKSPACE_BUSY")) {
      Path marker = root.resolve("workspace.binding");
      byte[] expected = text("wp01-host-1", hostId, workspaceId);
      if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
        try (var children = Files.list(root)) {
          if (children.anyMatch(p -> !p.getFileName().toString().equals("workspace.lock")))
            throw new IOException("HOST_WORKSPACE_NOT_EMPTY");
        }
        writeNew(root.resolve("workspace.instance"), text(UUID.randomUUID().toString()));
        writeNew(marker, expected);
      }
      matches(marker, expected, "HOST_WORKSPACE_IDENTITY_MISMATCH");
      Path instanceFile = root.resolve("workspace.instance");
      if (!Files.isRegularFile(instanceFile, LinkOption.NOFOLLOW_LINKS))
        throw new IOException("HOST_WORKSPACE_INSTANCE_MISSING");
      try (var input = Files.newInputStream(instanceFile, LinkOption.NOFOLLOW_LINKS)) {
        instance = input.readNBytes(38);
      }
      String instanceText = new String(instance, StandardCharsets.UTF_8);
      if (!instanceText.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\n"))
        throw new IOException("HOST_WORKSPACE_INSTANCE_INVALID");
      fingerprint =
          PackageDigest.ofBytes(
              text("wp01-workspace-1", root.toString(), hostId, workspaceId, instanceText));
      childDirectory(root.resolve("locks"));
    }
  }

  public String hostId() {
    return hostId;
  }

  public String workspaceId() {
    return workspaceId;
  }

  public PackageDigest fingerprint() {
    return fingerprint;
  }

  /** Database claim must already exist; this lock never grants a different host an attempt. */
  public Lease acquire(InstallationAttempt attempt) throws IOException {
    matches(root.resolve("workspace.instance"), instance, "HOST_WORKSPACE_INSTANCE_CHANGED");
    if (!hostId.equals(attempt.hostId()) || !workspaceId.equals(attempt.workspaceId()))
      throw new IOException("ATTEMPT_HOST_WORKSPACE_MISMATCH");
    if (attempt.resourcesReleased()) throw new IOException("ATTEMPT_ALREADY_RELEASED");
    matches(
        root.resolve("workspace.binding"),
        text("wp01-host-1", hostId, workspaceId),
        "HOST_WORKSPACE_IDENTITY_MISMATCH");
    Path locks = root.resolve("locks");
    requireDirectory(locks);
    var channel = channel(locks.resolve(attempt.directoryKey() + ".lock"));
    FileLock lock = null;
    try {
      lock = lock(channel, "ATTEMPT_BUSY");
      Path owned = root.resolve(attempt.directoryKey());
      var lease = new Lease(owned, attempt, channel, lock);
      lease.prepare();
      return lease;
    } catch (IOException | RuntimeException failure) {
      if (lock != null) lock.close();
      channel.close();
      throw failure;
    }
  }

  public final class Lease implements AutoCloseable {
    private final Path directory;
    private final InstallationAttempt attempt;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed, cleaned;

    private Lease(Path directory, InstallationAttempt attempt, FileChannel channel, FileLock lock) {
      this.directory = directory;
      this.attempt = attempt;
      this.channel = channel;
      this.lock = lock;
    }

    private void prepare() throws IOException {
      if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
        if (attempt.phase().equals("TERMINATED")) return;
        if (!attempt.phase().equals("PREPARING"))
          throw new IOException("ATTEMPT_WORKSPACE_MISSING");
        Files.createDirectory(directory);
      }
      requireDirectory(directory);
      Path marker = directory.resolve("owner.binding");
      if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
        try (var children = Files.list(directory)) {
          if (children.findAny().isPresent())
            throw new IOException("ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
        }
        // Removal may have stopped after deleting the marker but before deleting the empty root.
        // Only retained terminal history permits this; a started process never gets recreated.
        if (attempt.phase().equals("TERMINATED")) return;
        if (!attempt.phase().equals("PREPARING"))
          throw new IOException("ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
        writeNew(marker, binding(attempt));
      }
      matches(marker, binding(attempt), "ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
      childDirectory(directory.resolve("scratch"));
    }

    public Path directory() throws IOException {
      ensureOpen();
      return directory;
    }

    public Path scratch() throws IOException {
      ensureOpen();
      if (cleaned) throw new IOException("ATTEMPT_ARTIFACTS_CLEANED");
      Path result = directory.resolve("scratch");
      requireDirectory(result);
      return result;
    }

    /** Does not create a missing process directory or infer whether a process ever existed. */
    public Path processDirectory() throws IOException {
      ensureOpen();
      return directory.resolve("process");
    }

    /** Durable host fact outside the tree being deleted. Only after DB terminal + real exit. */
    public void authorizeProcessCleanup(InstallationAttempt terminal,
        io.gewu.platform.verifier.ProcessSupervisor.Observation observation) throws IOException {
      requireTerminal(terminal);
      if (observation == null || !observation.terminationProven())
        throw new IOException("PROCESS_TERMINATION_NOT_PROVEN");
      if (processCleanupAuthorized(terminal)) return;
      Path pending = directory.resolve("cleanup-authorized.pending");
      Files.deleteIfExists(pending);
      writeNew(pending, binding(terminal));
      Files.move(pending, directory.resolve("cleanup.authorized"), StandardCopyOption.ATOMIC_MOVE);
    }

    public boolean processCleanupAuthorized(InstallationAttempt terminal) throws IOException {
      requireTerminal(terminal);
      Path marker = directory.resolve("cleanup.authorized");
      if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
      matches(marker, binding(terminal), "CLEANUP_AUTHORIZATION_MISMATCH");
      return true;
    }

    private void requireTerminal(InstallationAttempt terminal) throws IOException {
      ensureOpen();
      if (!Arrays.equals(binding(attempt), binding(terminal)))
        throw new IOException("ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
      if (!Set.of("TERMINATED", "CLEANED").contains(terminal.phase()))
        throw new IOException("ATTEMPT_NOT_TERMINAL");
    }

    /** Caller has closed T04 Session and PreparedMaterial; DB terminal history must be retained. */
    public void cleanup(InstallationAttempt terminal) throws IOException {
      ensureOpen();
      if (!Arrays.equals(binding(attempt), binding(terminal)))
        throw new IOException("ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
      if (!Set.of("TERMINATED", "CLEANED").contains(terminal.phase()))
        throw new IOException("ATTEMPT_NOT_TERMINAL");
      if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
        cleaned = true;
        return;
      }
      requireDirectory(directory);
      if (!Files.exists(directory.resolve("owner.binding"), LinkOption.NOFOLLOW_LINKS)) {
        try (var children = Files.list(directory)) {
          if (children.findAny().isPresent())
            throw new IOException("ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
        }
        Files.delete(directory);
        cleaned = true;
        return;
      }
      matches(
          directory.resolve("owner.binding"),
          binding(attempt),
          "ATTEMPT_WORKSPACE_IDENTITY_MISMATCH");
      if (Files.exists(processDirectory(), LinkOption.NOFOLLOW_LINKS)) {
        if (!processCleanupAuthorized(terminal)) throw new IOException("PROCESS_EVIDENCE_STILL_PRESENT");
        requireDirectory(processDirectory());
        try (var paths = Files.walk(processDirectory())) {
          for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
      }
      // Host root/identity verified, exact deterministic attempt directory only. Never
      // FOLLOW_LINKS.
      if (!directory.getParent().equals(root) || !directory.toRealPath().equals(directory))
        throw new IOException("ATTEMPT_WORKSPACE_BOUNDARY");
      try (var paths = Files.walk(directory)) {
        for (var path : paths.sorted(Comparator.reverseOrder()).toList())
          if (!path.equals(directory) && !path.equals(directory.resolve("owner.binding"))) Files.delete(path);
      }
      // Keep identity until every resumable cleanup marker and child has actually been removed.
      Files.delete(directory.resolve("owner.binding"));
      Files.delete(directory);
      cleaned = true;
      // Keep the separate lock file: deleting a locked inode could admit a second coordinator.
    }

    private void ensureOpen() throws IOException {
      if (closed || !lock.isValid()) throw new IOException("ATTEMPT_LEASE_CLOSED");
    }

    public void close() throws IOException {
      if (closed) return;
      try {
        lock.close();
      } finally {
        channel.close();
        closed = true;
      }
    }
  }

  private static byte[] binding(InstallationAttempt a) {
    return text(
        "wp01-attempt-1",
        a.operationId(),
        a.attemptId(),
        a.tenantId(),
        a.orgId(),
        a.spaceId(),
        a.actorId(),
        a.hostId(),
        a.workspaceId(),
        a.directoryKey(),
        a.digest(),
        a.profileDigest(),
        a.sdkDigest(),
        a.trustPolicyDigest(),
        a.materialUseId());
  }

  private static byte[] text(String... values) {
    return (String.join("\n", values) + "\n").getBytes(StandardCharsets.UTF_8);
  }

  private static void requireDirectory(Path path) throws IOException {
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(path)
        || !path.toRealPath().equals(path)) throw new IOException("HOST_WORKSPACE_UNAVAILABLE");
  }

  private static void childDirectory(Path path) throws IOException {
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(path);
    requireDirectory(path);
  }

  private static FileChannel channel(Path path) throws IOException {
    if (Files.isSymbolicLink(path)) throw new IOException("HOST_WORKSPACE_UNAVAILABLE");
    return FileChannel.open(
        path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
  }

  private static FileLock lock(FileChannel channel, String code) throws IOException {
    try {
      var lock = channel.tryLock();
      if (lock == null) throw new IOException(code);
      return lock;
    } catch (OverlappingFileLockException busy) {
      throw new IOException(code);
    }
  }

  private static void matches(Path path, byte[] expected, String code) throws IOException {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException(code);
    try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      if (!Arrays.equals(input.readNBytes(expected.length + 1), expected))
        throw new IOException(code);
    }
  }

  private static void writeNew(Path path, byte[] bytes) throws IOException {
    try (var out =
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      var buffer = ByteBuffer.wrap(bytes);
      while (buffer.hasRemaining()) out.write(buffer);
      out.force(true);
    }
  }
}
