package io.gewu.platform.packages.installation.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/**
 * Advances durable, already-authorized responsibilities. Never accepts plugin results from callers.
 * Local handles are bounded conveniences; DB ownership and host evidence remain authoritative.
 */
public final class InstallationCoordinator implements AutoCloseable {
  public record Progress(Installation row, boolean resourcesReleased, String reason) {}

  private final InstallationStore store;
  private final AdmissionStore materials;
  private final ObjectStore objects;
  private final HostWorkspace host;
  private final ValidationProfile profile;
  private final TrustedPluginPolicy trust;
  private final ValidationBinding binding;
  private final ControlledEntryValidator validator;
  private final ProcessSupervisor supervisor;
  private final String serviceActor;
  private final Duration timeout;
  private final int capacity;
  private final Map<String, Live> active = new HashMap<>();
  private boolean closed;

  public InstallationCoordinator(
      InstallationStore store,
      AdmissionStore materials,
      ObjectStore objects,
      HostWorkspace host,
      ValidationProfile profile,
      byte[] adminTrustPolicy,
      ProcessSupervisor supervisor,
      String serviceActor,
      Duration timeout,
      int capacity)
      throws IOException {
    this.store = Objects.requireNonNull(store);
    this.materials = Objects.requireNonNull(materials);
    this.objects = Objects.requireNonNull(objects);
    this.host = Objects.requireNonNull(host);
    this.profile = Objects.requireNonNull(profile);
    this.supervisor = Objects.requireNonNull(supervisor);
    this.serviceActor = new Identity(serviceActor).value();
    if (timeout == null
        || timeout.compareTo(Duration.ofSeconds(1)) < 0
        || timeout.compareTo(Duration.ofMinutes(5)) > 0
        || capacity < 1
        || capacity > 256)
      throw new IllegalArgumentException("bounded coordinator capacity and deadline required");
    this.timeout = timeout;
    this.capacity = capacity;
    byte[] policy = Objects.requireNonNull(adminTrustPolicy).clone();
    trust = TrustedPluginPolicy.read(new ByteArrayInputStream(policy));
    binding =
        new ValidationBinding(
            PackageDigest.ofBytes(
                (VerificationRequest.PROFILE_ID
                        + "|"
                        + ValidationProfile.ID
                        + "|"
                        + profile.description())
                    .getBytes(StandardCharsets.UTF_8)),
            supervisor.sdkDigest(),
            PackageDigest.ofBytes(policy));
    validator = new ControlledEntryValidator(profile, trust, supervisor);
  }

  public ValidationBinding binding() {
    return binding;
  }

  public String serviceActor() {
    return serviceActor;
  }

  /** Bounded hints only: advance always re-reads authoritative ownership and retained history. */
  public synchronized List<InstallationStore.Candidate> pendingLocalCandidates() {
    return active.values().stream().map(live -> new InstallationStore.Candidate(
        live.row.tenantId(), live.row.orgId(), live.row.operationId())).toList();
  }

  /**
   * One bounded advancement. A scheduler retries the same operation; it never invents a new run.
   */
  /** 推进一次持久安装责任。先查原尝试和宿主绑定，未知进程结果不能通过再启动一个插件进程来掩盖。 */
  public synchronized Progress advance(Scope scope, String operation) throws IOException {
    if (closed) throw new IOException("COORDINATOR_CLOSED");
    var row = store.get(scope, operation);
    String key = scope.spaceId() + "/" + operation;
    Live live = active.get(key);
    if (live != null && !Objects.equals(live.row.attemptId(), row.attemptId())) {
      var prior = store.attempt(scope, operation, live.row.attemptId());
      if (!prior.resourcesReleased() || !live.artifactsCleaned)
        throw new IOException("PRIOR_ATTEMPT_STILL_REFERENCED");
      live.lease.close();
      active.remove(key);
      live = null;
    }
    if (row.state() != PackageState.UPLOADED
        && row.state() != PackageState.VALIDATING
        && row.state() != PackageState.AVAILABLE
        && row.state() != PackageState.DISABLED
        && row.state() != PackageState.REJECTED)
      return new Progress(row, false, "INSTALLATION_NOT_RUNNABLE");
    boolean terminal = terminal(row);
    boolean cancelling = !terminal && store.cancelRequested(scope, operation, row.materialUseId());
    if (!terminal
        && !cancelling
        && (!row.binding().equals(binding)
            || !row.binding().sdkDigest().equals(supervisor.sdkDigest())
            || !trust.permits(new Identity(scope.spaceId()), new PackageDigest(row.digest()))))
      return new Progress(row, false, "VALIDATION_POLICY_OR_RUNTIME_MISMATCH");
    if (row.attemptId() == null && active.size() >= capacity)
      return new Progress(row, false, "HOST_CAPACITY_WAIT");
    if (row.state() == PackageState.UPLOADED) {
      row =
          store.claim(
              scope,
              operation,
              host.hostId(),
              host.workspaceId(),
              UUID.randomUUID().toString(),
              row.binding(),
              actor(row));
    }
    var history = store.attempt(scope, operation, row.attemptId());
    if (history.resourcesReleased()) {
      if (live != null) {
        if (!live.artifactsCleaned) throw new IOException("LOCAL_CLEANUP_NOT_CONFIRMED");
        live.lease.close();
        active.remove(key);
      }
      return new Progress(row, true, "COMPLETED");
    }
    if (live == null) {
      if (active.size() >= capacity) return new Progress(row, false, "HOST_CAPACITY_WAIT");
      store.bindWorkspace(
          scope,
          operation,
          host.hostId(),
          row.attemptId(),
          host.workspaceId(),
          host.fingerprint(),
          actor(row));
      var lease = host.acquire(history);
      live = new Live(row, lease, history.phase().equals("PREPARING"));
      active.put(key, live);
    }
    if (terminal(row)) return cleanup(key, row, live);
    var context =
        new ValidationContext(new Identity(row.attemptId()), live.lease.scratch(), () -> false);

    if (cancelling
        && live.session == null
        && live.mayLaunch
        && !Files.exists(live.lease.processDirectory(), LinkOption.NOFOLLOW_LINKS)) {
      var statics = live.material == null ? live.staticFailure : live.material.staticResult();
      var rejected =
          store.reject(
              scope, RejectionEvidence.beforeEntryCancellation(row, history, statics), actor(row));
      return cleanup(key, rejected, live);
    }

    if (live.session == null && !live.mayLaunch) {
      // Existing STARTING/RUNNING belongs to a previous coordinator. No absence-based relaunch.
      Path process = live.lease.processDirectory();
      if (!Files.isRegularFile(process.resolve("request.bin"), LinkOption.NOFOLLOW_LINKS))
        throw new IOException("ENTRY_START_OUTCOME_UNKNOWN");
      live.session =
          validator.recover(
              new Identity(row.spaceId()),
              new Identity(row.attemptId()),
              new PackageDigest(row.digest()),
              process);
    }
    if (live.session == null) {
      if (live.staticFailure == null && live.material == null) {
        try {
          live.material = prepare(row, context);
        } catch (MaterialPreparer.Rejected rejected) {
          live.staticFailure = rejected.result();
        }
      }
      if (live.staticFailure != null) {
        var rejected =
            store.reject(
                scope,
                RejectionEvidence.staticFailure(row, host.hostId(), binding, live.staticFailure),
                actor(row));
        return cleanup(key, rejected, live);
      }
      store.beginEntry(scope, operation, host.hostId(), row.attemptId(), actor(row));
      Path process = live.lease.processDirectory();
      if (Files.exists(process, LinkOption.NOFOLLOW_LINKS))
        throw new IOException("ENTRY_DIRECTORY_ALREADY_EXISTS");
      Files.createDirectory(process);
      // Before calling code which might create a process, revoke this local permission to launch.
      live.mayLaunch = false;
      live.session =
          validator.start(
              new Identity(row.spaceId()),
              new Identity(row.attemptId()),
              live.material,
              process,
              timeout,
              context);
    }
    cancelling = store.cancelRequested(scope, operation, row.materialUseId());
    var observation = cancelling ? live.session.cancel() : live.session.query();
    if (!observation.terminationProven()) {
      if (observation.state() == ProcessSupervisor.State.RUNNING)
        store.entryRunning(scope, operation, host.hostId(), row.attemptId(), actor(row));
      return new Progress(row, false, "ENTRY_" + observation.state());
    }
    if (cancelling) {
      var rejected =
          store.reject(
              scope,
              RejectionEvidence.afterEntryCancellation(
                  row,
                  live.material == null ? null : live.material.staticResult(),
                  live.session.request(),
                  observation),
              actor(row));
      return cleanup(key, rejected, live);
    }
    if (live.material == null) live.material = prepare(row, context);
    Installation finished;
    if (observation.successful()) {
      var registration =
          RegistrationEvidence.checked(
              row,
              host.hostId(),
              binding,
              live.material.staticResult(),
              live.material.staticResult().inventory().manifest(),
              live.session.request(),
              observation);
      try {
        finished = store.publish(scope, registration, actor(row));
      } catch (AdmissionException conflict) {
        if (!conflict.code().equals("PACKAGE_VERSION_CONFLICT")) throw conflict;
        finished =
            store.reject(
                scope, RejectionEvidence.packageIdentityConflict(registration), actor(row));
      }
    } else {
      finished =
          store.reject(
              scope,
              RejectionEvidence.entryFailure(
                  row,
                  host.hostId(),
                  binding,
                  live.material.staticResult(),
                  live.session.request(),
                  observation),
              actor(row));
    }
    return cleanup(key, finished, live);
  }

  private Progress cleanup(String key, Installation row, Live live) throws IOException {
    var history = store.attempt(row.scope(), row.operationId(), row.attemptId());
    if (!terminal(row)) throw new IOException("INSTALLATION_NOT_TERMINAL");
    if (!live.artifactsCleaned) {
      Path process = live.lease.processDirectory();
      if (live.session == null && Files.exists(process, LinkOption.NOFOLLOW_LINKS)
          && !live.lease.processCleanupAuthorized(history))
        live.session =
            validator.recover(
                new Identity(row.spaceId()),
                new Identity(row.attemptId()),
                new PackageDigest(row.digest()),
                process);
      if (live.session != null) {
        if (!live.lease.processCleanupAuthorized(history))
          live.lease.authorizeProcessCleanup(history, live.session.query());
        live.session.close();
        // 只有真实关闭成功才丢弃句柄。后续目录清理可失败重试，不能再次查询已关闭会话。
        live.session = null;
      }
      if (live.material != null) live.material.close();
      live.lease.cleanup(history);
      live.artifactsCleaned = true;
    }
    store.finishCleanup(row.scope(), row.operationId(), host.hostId(), row.attemptId(), actor(row));
    live.lease.close();
    active.remove(key);
    // 释放证据只属于此 attempt。提交后可能已接纳下一周期，不能重新读目录把旧完成信号附给新周期。
    return new Progress(row, true, "COMPLETED");
  }

  private PreparedMaterial prepare(Installation row, ValidationContext context) throws IOException {
    var raw = materials.get(row.scope(), row.sourceOperationId());
    if (!Admission.READY.equals(raw.phase()) || !row.digest().equals(raw.digest()))
      throw new IOException("MATERIAL_IDENTITY_MISMATCH");
    var source =
        new PackageMaterial(
            row.sourceOperationId(),
            () -> {
              var current = store.get(row.scope(), row.operationId());
              var use =
                  materials.materialUse(row.scope(), row.sourceOperationId(), row.materialUseId());
              if (!Objects.equals(current.attemptId(), row.attemptId())
                  || !current.materialUseId().equals(row.materialUseId())
                  || use == null
                  || use.released()
                  || !use.purpose().equals("INSTALL")
                  || !use.holderId().equals(row.operationId())
                  || !use.actorId().equals(row.actorId()))
                throw new IOException("INSTALL_MATERIAL_PROTECTION_MISSING");
              var stored = objects.open(raw.objectKey(), raw.versionId());
              if (stored.size() != raw.byteSize()) {
                stored.close();
                throw new IOException("MATERIAL_SIZE_MISMATCH");
              }
              return new FilterInputStream(stored.stream()) {
                @Override
                public void close() throws IOException {
                  stored.close();
                }
              };
            },
            new PackageDigest(row.digest()));
    var prepared = new MaterialPreparer(profile).prepare(source, context);
    if (prepared.byteSize() != raw.byteSize()) {
      prepared.close();
      throw new IOException("MATERIAL_SIZE_MISMATCH");
    }
    return prepared;
  }

  private AuditActor actor(Installation row) {
    return new AuditActor(row.actorId(), serviceActor);
  }

  private static boolean terminal(Installation row) {
    return row.state() == PackageState.AVAILABLE || row.state() == PackageState.DISABLED
        || row.state() == PackageState.REJECTED;
  }

  @Override
  public synchronized void close() throws IOException {
    if (!active.isEmpty()) throw new IOException("COORDINATOR_HAS_PENDING_ATTEMPTS");
    closed = true;
  }

  private static final class Live {
    final Installation row;
    final HostWorkspace.Lease lease;
    boolean mayLaunch, artifactsCleaned;
    PreparedMaterial material;
    StaticValidationResult staticFailure;
    ControlledEntryValidator.Session session;

    Live(Installation row, HostWorkspace.Lease lease, boolean mayLaunch) {
      this.row = row;
      this.lease = lease;
      this.mayLaunch = mayLaunch;
    }
  }
}
