package io.gewu.platform.verifier;

import io.gewu.platform.contracts.Diagnostic;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.sdk.ConfigView;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 调用者负责可信包准入、受保护的材料与一次性私有目录。进程隔离控制超时，不是恶意代码沙箱。 */
public final class PlanningProcess {
  private final RuntimeLayout runtime;
  private final String classpath;

  public PlanningProcess(RuntimeLayout runtime, List<Path> codecLibraries) throws IOException {
    this.runtime = Objects.requireNonNull(runtime);
    runtime.validate();
    var entries = new ArrayList<String>();
    entries.add(runtime.classpath());
    for (var library : List.copyOf(codecLibraries)) {
      Path path = library.toAbsolutePath().normalize();
      if (!Files.isRegularFile(path) && !Files.isDirectory(path))
        throw new IOException("PLANNING_RUNTIME_LIBRARY_UNAVAILABLE");
      entries.add(path.toString());
    }
    classpath = String.join(File.pathSeparator,entries);
  }

  public static PlanningProcess currentExplodedOrPlainJars() throws IOException {
    try {
      var types = List.of(PlanningWire.class,tools.jackson.databind.ObjectMapper.class,
          tools.jackson.core.JsonParser.class,com.fasterxml.jackson.annotation.JsonProperty.class);
      var libraries = new ArrayList<Path>();
      for (var type : types)
        libraries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()));
      return new PlanningProcess(RuntimeLayout.currentExplodedOrPlainJars(),libraries);
    } catch (java.net.URISyntaxException | IllegalArgumentException invalid) {
      throw new IOException("EXTERNAL_PLANNING_RUNTIME_REQUIRED",invalid);
    }
  }

  public PackageDigest sdkDigest() throws IOException { return runtime.sdkDigest(); }

  public PlanningWire.Response run(Path directory, VerificationRequest staged, PlanningWire.Request request,
      Duration limit) throws IOException, InterruptedException {
    if (limit.isZero() || limit.isNegative() || limit.compareTo(Duration.ofMinutes(1)) > 0)
      throw new IllegalArgumentException("planning deadline outside profile");
    var deadline = Instant.now().plus(limit);
    long expires = System.nanoTime() + limit.toNanos();
    if (!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("PLANNING_DIRECTORY");
    Path root = directory.toRealPath();
    if (!request.attemptId().equals(staged.attemptId()) || !request.packageDigest().equals(staged.packageDigest())
        || !runtime.sdkDigest().equals(staged.sdkDigest()))
      throw new IOException("PLANNING_BINDING");
    String payload = PlanningWire.write(request);
    Files.writeString(root.resolve("planning-request.json"),payload,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
    VerificationWire.writeRequest(root.resolve("staged-package.bin"),staged);
    if (expires - System.nanoTime() <= 0) throw new IOException("PLANNING_DEADLINE");
    var builder = new ProcessBuilder(runtime.javaExecutable().toString(),"-Xmx96m","-Dfile.encoding=UTF-8","-cp",
        classpath,PlannerMain.class.getName(),root.toString(),deadline.toString());
    var systemRoot = builder.environment().get("SystemRoot");
    var windir = builder.environment().get("WINDIR");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot",systemRoot);
    if (windir != null) builder.environment().put("WINDIR",windir);
    var child = builder.directory(root.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      long remaining = expires - System.nanoTime();
      if (remaining <= 0 || !child.waitFor(remaining,TimeUnit.NANOSECONDS) || expires - System.nanoTime() <= 0) {
        stop(child);
        throw new IOException("PLANNING_TIMED_OUT");
      }
      if (child.exitValue() == 4) throw new IOException("PLANNING_TIMED_OUT");
      if (child.exitValue() != 0) throw new IOException("PLANNING_RESULT_UNAVAILABLE");
      return checked(request,payload,PlannerMain.read(root.resolve("planning-response.json")));
    } catch (InterruptedException interrupted) {
      try { stop(child); }
      finally { Thread.currentThread().interrupt(); }
      throw interrupted;
    }
  }

  private static void stop(Process child) throws TerminationUnknown {
    if (child.isAlive()) child.destroyForcibly();
    boolean interrupted = false;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    try {
      while (child.isAlive()) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TerminationUnknown(child);
        try { child.waitFor(remaining,TimeUnit.NANOSECONDS); }
        catch (InterruptedException repeated) { interrupted = true; }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** 终止无法证明时，材料和工作目录由调用方保留，避免把未知当作进程已停止。 */
  public static final class TerminationUnknown extends IOException {
    private final transient Process child;
    private TerminationUnknown(Process child) {
      super("PLANNING_TERMINATION_UNKNOWN");
      this.child = child;
    }
    public boolean terminationProven() { return !child.isAlive(); }
  }

  private static PlanningWire.Response checked(PlanningWire.Request request,String payload,String reply) throws IOException {
    try {
      var response = PlanningWire.response(reply);
      if (!response.requestDigest().equals(PlanningWire.digest(payload)) || response.phase() != request.phase())
        throw new IOException("PLANNING_RESULT_BINDING");
      if (response.code().equals("OK")) {
        if (response.diagnostics().stream().anyMatch(d -> d.severity() == Diagnostic.Severity.ERROR))
          throw new IOException("PLANNING_RESULT_INVALID");
        if (response.phase() == PlanningWire.Phase.DISCOVER) {
          var ports = NodePlanningPass.ordered(response.ports());
          if (!request.dynamicPorts() && !ports.equals(NodePlanningPass.ordered(request.fixedPorts())))
            throw new IOException("PLANNING_RESULT_BINDING");
        } else {
          if (response.resolved().diagnostics().stream().anyMatch(d -> d.severity() == Diagnostic.Severity.ERROR))
            throw new IOException("PLANNING_RESULT_INVALID");
          var config = new ConfigurationJsonCodec().canonicalize(request.configJson());
          var ports = NodePlanningPass.ordered(request.discoveredPorts());
          NodePlanningPass.checkInputs(ports,request.inputs());
          NodePlanningPass.checkResolved(request,new ConfigView(config.value()),ports,response.resolved());
        }
      }
      return response;
    } catch (RuntimeException rejected) {
      throw new IOException("PLANNING_RESULT_INVALID");
    }
  }
}
