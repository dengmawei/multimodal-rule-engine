package io.gewu.platform.packages.loading;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import io.gewu.platform.packages.validation.checks.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/**
 * Package-service internal use case, not an HTTP install endpoint. T05 owns durable attempt and
 * source use.
 */
public final class ControlledEntryValidator {
  private final ValidationProfile profile;
  private final TrustedPluginPolicy trust;
  private final ProcessSupervisor supervisor;

  public ControlledEntryValidator(
      ValidationProfile profile, TrustedPluginPolicy trust, ProcessSupervisor supervisor) {
    this.profile = Objects.requireNonNull(profile);
    this.trust = Objects.requireNonNull(trust);
    this.supervisor = Objects.requireNonNull(supervisor);
  }

  /**
   * Caller supplies an exclusively reserved empty directory and authenticated space. Ownership
   * transfers after validation.
   */
  public Session start(
      Identity space,
      Identity attempt,
      PreparedMaterial material,
      Path directory,
      Duration deadline,
      ValidationContext context)
      throws IOException {
    if (!trust.permits(space, material.digest())) throw new IOException("PLUGIN_NOT_TRUSTED");
    if (!profile.equals(material.profile())) throw new IOException("VALIDATION_PROFILE_MISMATCH");
    if (!material.staticResult().staticChecksPassed())
      throw new IOException("STATIC_CHECKS_REQUIRED");
    context.checkCancelled();
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("ATTEMPT_DIRECTORY");
    Path owned = directory.toRealPath();
    try (var files = Files.list(owned)) {
      if (files.findAny().isPresent()) throw new IOException("ATTEMPT_NOT_EMPTY_USE_QUERY");
    }
    InputStream lease = material.openOriginal();
    try {
      VerificationRequest request;
      try (var workspace = new Workspace(context.tempParent())) {
        var reader = new ArchiveReader();
        var raw =
            reader.snapshot(
                new PackageMaterial(
                    material.staticResult().sourceIdentity(),
                    material::openOriginal,
                    material.digest()),
                workspace,
                profile,
                context);
        if (!raw.digest().equals(material.digest())) throw new IOException("DIGEST_MISMATCH");
        var index = reader.read(raw.path(), workspace, new Budget(profile), context);
        var manifest =
            new ManifestJsonCodec()
                .read(JsonDocuments.text(index.requireFile("manifest.json"), profile));
        var jars = new StructureChecker().check(index, manifest);
        var copies = new ArrayList<VerificationRequest.Jar>();
        for (int i = 0; i < jars.size(); i++) {
          context.checkCancelled();
          var entry = index.requireFile(jars.get(i));
          String name = "library-" + i + ".jar";
          Files.copy(entry.content(), owned.resolve(name));
          copies.add(new VerificationRequest.Jar(name, entry.digest(), entry.bytes()));
        }
        request =
            new VerificationRequest(
                attempt,
                space,
                material.digest(),
                supervisor.sdkDigest(),
                PackageDigest.ofBytes(
                    (VerificationRequest.PROFILE_ID
                            + "|"
                            + ValidationProfile.ID
                            + "|"
                            + profile.description())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                manifest.backend().plannerClass(),
                manifest.backend().factoryClass(),
                copies, VerificationRequest.extensions(manifest.backend()),
                VerificationRequest.SamplingBinding.from(manifest));
      }
      context.checkCancelled();
      // Policy is an immutable admin-selected snapshot. The coordinator must bind its revision to
      // the attempt.
      var session = new Session(owned, lease, supervisor, request);
      try {
        supervisor.start(owned, request, deadline);
      } catch (IOException e) {
        if (!Files.exists(owned.resolve("request.bin"))) throw e;
        session.launchIssue = "LAUNCH_RESULT_UNKNOWN";
        // Do not erase the process evidence or release the pin after a launch outcome becomes
        // unknown.
      }
      return session;
    } catch (IOException | RuntimeException | Error e) {
      if (!Files.exists(owned.resolve("request.bin"))) {
        try {
          removeOwned(owned);
        } catch (IOException cleanup) {
          e.addSuppressed(cleanup);
        }
        try {
          lease.close();
        } catch (IOException release) {
          e.addSuppressed(release);
        }
      }
      throw e;
    }
  }

  /** Reattach to the same local evidence after coordinator restart; never starts a new process. */
  public Session recover(Identity space, Identity attempt, PackageDigest digest, Path directory)
      throws IOException {
    Path owned = directory.toRealPath();
    var request = VerificationWire.readRequest(owned.resolve("request.bin"));
    if (!space.equals(request.spaceId())
        || !attempt.equals(request.attemptId())
        || !digest.equals(request.packageDigest()))
      throw new IOException("ATTEMPT_IDENTITY_CONFLICT");
    return new Session(owned, null, supervisor, request);
  }

  public static final class Session implements AutoCloseable {
    private final Path directory;
    private final InputStream materialPin;
    private final ProcessSupervisor supervisor;
    private final VerificationRequest request;
    private String launchIssue;
    private ProcessSupervisor.Observation terminated;
    private boolean filesRemoved, closed;

    private Session(
        Path directory,
        InputStream materialPin,
        ProcessSupervisor supervisor,
        VerificationRequest request) {
      this.directory = directory;
      this.materialPin = materialPin;
      this.supervisor = supervisor;
      this.request = request;
    }

    public VerificationRequest request() {
      return request;
    }

    public String launchIssue() {
      return launchIssue;
    }

    /**
     * Persist this locator with the coordinator attempt before considering the operation handed
     * off.
     */
    public Path evidenceDirectory() {
      return directory;
    }

    public synchronized ProcessSupervisor.Observation query() throws IOException {
      if (closed) throw new IOException("SESSION_CLOSED");
      if (terminated != null) return terminated;
      var observation = supervisor.query(directory);
      if (observation.terminationProven()) terminated = observation;
      return observation;
    }

    public synchronized ProcessSupervisor.Observation cancel() throws IOException {
      if (closed) throw new IOException("SESSION_CLOSED");
      if (terminated != null) return terminated;
      var observation = supervisor.cancel(directory);
      if (observation.terminationProven()) terminated = observation;
      return observation;
    }

    /**
     * Caller persists report/termination facts before releasing this local session; source DB use
     * is separate.
     */
    @Override
    public synchronized void close() throws IOException {
      if (closed) return;
      if (!filesRemoved) {
        if (!query().terminationProven()) throw new IOException("PROCESS_TERMINATION_NOT_PROVEN");
        removeOwned(directory);
        filesRemoved = true;
      }
      if (materialPin != null) materialPin.close();
      closed = true;
    }
  }

  private static void removeOwned(Path root) throws IOException {
    // No FOLLOW_LINKS; root is the explicitly transferred host-created attempt directory.
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
    try (var files = Files.walk(root)) {
      for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
    }
  }
}
