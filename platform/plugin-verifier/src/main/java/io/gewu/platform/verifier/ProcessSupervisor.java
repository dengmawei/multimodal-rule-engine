package io.gewu.platform.verifier;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Local process adapter owned by package service. A caller must hold trust, admission and durable
 * material use.
 */
public final class ProcessSupervisor {
  private final Map<Path, Process> children = new ConcurrentHashMap<>();
  private final RuntimeLayout runtime;

  public ProcessSupervisor() throws IOException {
    this(RuntimeLayout.currentExplodedOrPlainJars());
  }

  public ProcessSupervisor(RuntimeLayout runtime) throws IOException {
    this.runtime = Objects.requireNonNull(runtime);
    runtime.validate();
  }

  public io.gewu.platform.contracts.PackageDigest sdkDigest() throws IOException {
    return runtime.sdkDigest();
  }

  public enum State {
    RUNNING,
    COMPLETED,
    LAUNCH_FAILED,
    CANCELLED,
    TIMED_OUT,
    TERMINATED_UNCONFIRMED,
    UNKNOWN
  }

  public record Observation(
      State state, long pid, boolean terminationProven, VerificationResult result) {
    public boolean successful() {
      return state == State.COMPLETED
          && terminationProven
          && result != null
          && result.status() == VerificationResult.Status.PASS;
    }
  }

  public Observation start(Path directory, VerificationRequest request, Duration limit)
      throws IOException {
    Path root = root(directory);
    if (limit == null
        || limit.compareTo(Duration.ofSeconds(1)) < 0
        || limit.compareTo(Duration.ofMinutes(5)) > 0)
      throw new IllegalArgumentException("verification deadline outside profile");
    try (var channel =
            FileChannel.open(
                root.resolve("supervisor.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = lock(channel)) {
      Path input = root.resolve("request.bin");
      if (Files.exists(input, LinkOption.NOFOLLOW_LINKS)) {
        if (!VerificationWire.readRequest(input).equals(request))
          throw new IOException("ATTEMPT_IDENTITY_CONFLICT");
        return queryLocked(root);
      }
      VerificationWire.writeRequest(input, request);
      var intent = new Properties();
      intent.setProperty("deadline", Instant.now().plus(limit).toString());
      ProcessReceipt.write(root.resolve("launch.intent"), intent);
      try {
        runtime.validate();
        if (!request.sdkDigest().equals(runtime.sdkDigest())) throw new IOException("SDK_BINDING");
      } catch (IOException notStarted) {
        // This is before ProcessBuilder.start. Retain an explicit negative fact, not absence
        // of a PID. Replays after environment repair query the same attempt, never launch it.
        var failure = new Properties();
        failure.setProperty("code", "RUNTIME_PREFLIGHT_FAILED");
        ProcessReceipt.write(root.resolve("launch.failed"), failure);
        return new Observation(State.LAUNCH_FAILED, 0, true, null);
      }
      ProcessBuilder builder =
          new ProcessBuilder(
              runtime.javaExecutable().toString(),
              "-Xmx96m",
              "-Dfile.encoding=UTF-8",
              "-cp",
              runtime.classpath(),
              VerifierMain.class.getName(),
              input.toString(),
              root.resolve("result.bin").toString(),
              intent.getProperty("deadline"));
      String systemRoot = builder.environment().get("SystemRoot"),
          windir = builder.environment().get("WINDIR");
      builder.environment().clear();
      if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
      if (windir != null) builder.environment().put("WINDIR", windir);
      builder
          .directory(root.toFile())
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD);
      Process child;
      try {
        child = builder.start();
      } catch (IOException launchFailed) {
        var failure = new Properties();
        failure.setProperty("code", "PROCESS_START_FAILED");
        ProcessReceipt.write(root.resolve("launch.failed"), failure);
        return new Observation(State.LAUNCH_FAILED, 0, true, null);
      }
      children.put(root, child);
      // A child writes hello and waits. Persist PID+start before creating the execution gate.
      ProcessReceipt.write(
          root.resolve("process.receipt"), ProcessReceipt.identity(request, child.toHandle()));
      var grant = new Properties();
      grant.setProperty("attempt", request.attemptId().value());
      ProcessReceipt.write(root.resolve("execute.gate"), grant);
      return queryLocked(root);
    }
  }

  public Observation query(Path directory) throws IOException {
    Path root = root(directory);
    try (var channel =
            FileChannel.open(
                root.resolve("supervisor.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = lock(channel)) {
      return queryLocked(root);
    }
  }

  public Observation cancel(Path directory) throws IOException {
    Path root = root(directory);
    try (var channel =
            FileChannel.open(
                root.resolve("supervisor.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = lock(channel)) {
      var current = queryLocked(root);
      if (current.terminationProven()) return current;
      if (!Files.exists(root.resolve("cancel.intent")))
        ProcessReceipt.write(root.resolve("cancel.intent"), new Properties());
      return queryLocked(root);
    }
  }

  private Observation queryLocked(Path root) throws IOException {
    Path input = root.resolve("request.bin"), receiptPath = root.resolve("process.receipt");
    if (!Files.exists(input) || !Files.exists(root.resolve("launch.intent"))) return unknown(0);
    VerificationRequest request = VerificationWire.readRequest(input);
    if (Files.exists(root.resolve("launch.failed"))
        && !Files.exists(receiptPath)
        && !Files.exists(root.resolve("child.hello")))
      return new Observation(State.LAUNCH_FAILED, 0, true, null);
    if (!Files.exists(receiptPath)) receiptPath = root.resolve("child.hello");
    if (!Files.exists(receiptPath)) return unknown(0);
    Properties receipt = ProcessReceipt.read(receiptPath);
    if (!ProcessReceipt.matches(receipt, request)) return unknown(0);
    long pid;
    try {
      pid = Long.parseLong(receipt.getProperty("pid"));
      Instant.parse(receipt.getProperty("start"));
    } catch (RuntimeException e) {
      return unknown(0);
    }
    var handle = ProcessHandle.of(pid);
    boolean alive = false;
    if (handle.isPresent() && handle.get().isAlive()) {
      if (handle.get().info().startInstant().isEmpty()) return unknown(pid);
      alive = ProcessReceipt.sameProcess(receipt, handle.get());
      // Different start means PID reuse: do not signal the new process.
    }
    boolean cancelled = Files.exists(root.resolve("cancel.intent"));
    Instant deadline =
        Instant.parse(ProcessReceipt.read(root.resolve("launch.intent")).getProperty("deadline"));
    boolean expired = !Instant.now().isBefore(deadline);
    if (alive) {
      if (cancelled || expired) handle.orElseThrow().destroyForcibly();
      return new Observation(State.RUNNING, pid, false, null);
    }
    if (cancelled) {
      children.remove(root);
      return new Observation(State.CANCELLED, pid, true, result(root, request));
    }
    Process observed = children.get(root);
    Integer exit = null;
    if (observed != null && !observed.isAlive()) {
      exit = observed.exitValue();
      if (!Files.exists(root.resolve("exit.receipt"))) {
        var value = new Properties();
        value.setProperty("exit", exit.toString());
        ProcessReceipt.write(root.resolve("exit.receipt"), value);
      }
      children.remove(root);
    } else if (Files.exists(root.resolve("exit.receipt")))
      exit =
          Integer.parseInt(ProcessReceipt.read(root.resolve("exit.receipt")).getProperty("exit"));
    var result = result(root, request);
    if (exit != null
        && result != null
        && exit == (result.status() == VerificationResult.Status.PASS ? 0 : 2))
      return new Observation(State.COMPLETED, pid, true, result);
    if (expired || (exit != null && exit == 4))
      return new Observation(State.TIMED_OUT, pid, true, result);
    return new Observation(State.TERMINATED_UNCONFIRMED, pid, true, result);
  }

  private static VerificationResult result(Path root, VerificationRequest request)
      throws IOException {
    Path path = root.resolve("result.bin");
    if (!Files.exists(path)) return null;
    VerificationResult r;
    try {
      r = VerificationWire.readResult(path);
    } catch (IOException invalid) {
      return null;
    }
    return request.attemptId().equals(r.attemptId())
            && request.spaceId().equals(r.spaceId())
            && request.packageDigest().equals(r.packageDigest())
            && request.sdkDigest().equals(r.sdkDigest())
            && request.validationProfileDigest().equals(r.validationProfileDigest())
            && (r.status() != VerificationResult.Status.PASS
                || r.constructedEntries() == 2 + request.extensions().size())
        ? r
        : null;
  }

  private static Observation unknown(long pid) {
    return new Observation(State.UNKNOWN, pid, false, null);
  }

  private static FileLock lock(FileChannel channel) throws IOException {
    try {
      var lock = channel.tryLock();
      if (lock == null) throw new IOException("SUPERVISOR_BUSY");
      return lock;
    } catch (OverlappingFileLockException e) {
      throw new IOException("SUPERVISOR_BUSY", e);
    }
  }

  private static Path root(Path directory) throws IOException {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("ATTEMPT_DIRECTORY");
    return directory.toRealPath();
  }
}
