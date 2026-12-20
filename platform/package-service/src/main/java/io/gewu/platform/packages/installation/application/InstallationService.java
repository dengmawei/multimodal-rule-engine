package io.gewu.platform.packages.installation.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.admission.security.TestIdentityRealm.Authentication;
import io.gewu.platform.packages.installation.domain.*;

import io.gewu.platform.contracts.Diagnostic;
import java.time.Clock;
import java.util.*;
import java.util.function.BiPredicate;

/**
 * Authorized use cases; HTTP never supplies validation results, execution owners or SDK bindings.
 */
public final class InstallationService {
  public record Page<T>(List<T> items, String nextAfter) {
    public Page {
      items = List.copyOf(items);
    }
  }

  public record CatalogItem(
      String operationId,
      String packageDigest,
      String state,
      String catalogGeneration,
      String packageId,
      String packageVersion,
      String operatorType,
      String displayName,
      VersionDecision.Selection selection) {}

  public record ResourceStatus(
      String operationId,
      String catalogGeneration,
      String attemptId,
      String phase,
      boolean resourcesReleased) {}

  public record ControlReceipt(
      String operationId,
      String requestId,
      String action,
      String acceptedGeneration,
      String previousAttemptId) {}

  private final InstallationStore store;
  private final ValidationBinding binding;
  private final BiPredicate<Identity, PackageDigest> trusted;
  private final Clock clock;

  public InstallationService(
      InstallationStore store,
      ValidationBinding binding,
      BiPredicate<Identity, PackageDigest> trusted,
      Clock clock) {
    this.store = Objects.requireNonNull(store);
    this.binding = Objects.requireNonNull(binding);
    this.trusted = Objects.requireNonNull(trusted);
    this.clock = Objects.requireNonNull(clock);
  }

  public record Access(String spaceId, String actorId, boolean upload, boolean manage, boolean graphWrite) {}

  /** 只投影当前空间的操作提示。上传请求中的主体仍须由接纳接口逐次核验。 */
  public Access access(Authentication auth, String space) {
    var scope = authorize(auth, space, Permission.READ);
    var grants = auth.user().grants().get(scope);
    return new Access(space, auth.actorId(), grants.contains(Permission.UPLOAD),
        grants.contains(Permission.MANAGE), grants.contains(Permission.GRAPH_WRITE));
  }

  public OperationSnapshot install(
      Authentication auth, String space, String request, String source, PackageDigest digest) {
    var scope = authorize(auth, space, Permission.UPLOAD);
    new Identity(request);
    new Identity(source);
    trust(space, digest);
    return snapshot(store.accept(scope, actor(auth), request, source, digest, binding));
  }

  public OperationSnapshot query(Authentication auth, String space, String operation) {
    return snapshot(
        store.get(authorize(auth, space, Permission.READ), new Identity(operation).value()));
  }

  public OperationSnapshot byRequest(Authentication auth, String space, String request) {
    return snapshot(
        store.byRequest(
            authorize(auth, space, Permission.READ),
            auth.actorId(),
            new Identity(request).value()));
  }

  public OperationSnapshot catalog(Authentication auth, String space, PackageDigest digest) {
    var row = store.catalog(authorize(auth, space, Permission.READ), digest);
    if (row.state() != PackageState.AVAILABLE && row.state() != PackageState.DISABLED
        && !(row.catalogUseId() != null && Set.of(PackageState.UPLOADED,PackageState.VALIDATING,PackageState.REJECTED).contains(row.state())))
      throw new AdmissionException("CATALOG_NOT_AVAILABLE", 404);
    return snapshot(row);
  }

  public Page<CatalogItem> catalogPage(Authentication auth, String space, String after, int limit) {
    var scope = authorize(auth, space, Permission.READ);
    pageArguments(after, limit);
    var rows = store.catalogEntries(scope, after, limit + 1);
    var selections = store.selections(scope, rows);
    var items =
        rows.stream()
            .limit(limit)
            .map(
                row -> {
                  var manifest = storedManifest(row.manifestJson());
                  return new CatalogItem(
                      row.operationId(),
                      row.digest(),
                      row.state().name(),
                      Long.toString(row.catalogGeneration()),
                      manifest.packageId(),
                      manifest.packageVersion(),
                      manifest.operatorType(),
                      manifest.displayName(),
                      selections.get(row.digest()));
                })
            .toList();
    return new Page<>(
        items, rows.size() > limit ? items.get(items.size() - 1).operationId() : null);
  }

  public Manifest descriptor(Authentication auth, String space, PackageDigest digest) {
    var row = store.catalog(authorize(auth, space, Permission.READ), digest);
    if (row.state() != PackageState.AVAILABLE && row.state() != PackageState.DISABLED)
      throw new AdmissionException("CATALOG_NOT_AVAILABLE", 404);
    return storedManifest(row.manifestJson());
  }

  public Page<InstallationStore.AttemptSummary> attempts(
      Authentication auth, String space, String operation, String after, int limit) {
    var scope = authorize(auth, space, Permission.READ);
    new Identity(operation);
    pageArguments(after, limit);
    store.get(scope, operation);
    var rows = store.attempts(scope, operation, after, limit + 1);
    var items = rows.stream().limit(limit).toList();
    return new Page<>(items, rows.size() > limit ? items.get(items.size() - 1).attemptId() : null);
  }

  public InstallReport attemptReport(
      Authentication auth, String space, String operation, String attempt) {
    var scope = authorize(auth, space, Permission.READ);
    new Identity(operation);
    new Identity(attempt);
    var row = store.attempt(scope, operation, attempt);
    if (row.reportJson() == null) throw new AdmissionException("REPORT_NOT_READY", 409);
    return storedReport(row.reportJson());
  }

  private static void pageArguments(String after, int limit) {
    if (after != null) new Identity(after);
    if (limit < 1 || limit > 50) throw new IllegalArgumentException("bounded page required");
  }

  public InstallReport report(Authentication auth, String space, String operation) {
    var row = store.get(authorize(auth, space, Permission.READ), new Identity(operation).value());
    if (row.reportJson() == null) throw new AdmissionException("REPORT_NOT_READY", 409);
    return storedReport(row.reportJson());
  }

  private static Manifest storedManifest(String text) {
    try {
      return new ManifestJsonCodec().read(text);
    } catch (IllegalArgumentException invalid) {
      throw new AdmissionException("CATALOG_EVIDENCE_INVALID", 503);
    }
  }

  private static InstallReport storedReport(String text) {
    try {
      return new TransportJsonCodec().read(text, InstallReport.class);
    } catch (IllegalArgumentException invalid) {
      throw new AdmissionException("REPORT_EVIDENCE_INVALID", 503);
    }
  }

  public ResourceStatus resources(Authentication auth, String space, String operation) {
    var scope = authorize(auth, space, Permission.READ);
    var row = store.get(scope, new Identity(operation).value());
    if (row.attemptId() == null)
      return new ResourceStatus(
          operation, Long.toString(row.catalogGeneration()), null, "NOT_CLAIMED", false);
    var attempt = store.attempt(scope, operation, row.attemptId());
    return new ResourceStatus(
        operation,
        Long.toString(row.catalogGeneration()),
        attempt.attemptId(),
        attempt.phase(),
        attempt.resourcesReleased());
  }

  public ControlReceipt cancel(
      Authentication auth,
      String space,
      String operation,
      String request,
      long generation,
      String reason) {
    var scope = authorize(auth, space, Permission.MANAGE);
    new Identity(request);
    new Identity(operation);
    // Request replay must use its retained cycle, even if the current installation has advanced.
    try {
      var prior = store.cancellation(scope, auth.actorId(), request);
      return matchingCancellation(prior, operation, generation, reason);
    } catch (AdmissionException e) {
      if (!e.code().equals("CANCELLATION_NOT_FOUND")) throw e;
    }
    var row = store.get(scope, operation);
    try {
      return cancellation(
          store.requestCancel(
              scope, actor(auth), request, operation, row.materialUseId(), generation, reason));
    } catch (AdmissionException conflict) {
      if (!conflict.code().equals("REQUEST_CONFLICT")) throw conflict;
      // Another identical request can finish before this read sees the new cycle. Do not
      // retry the mutation against that cycle; resolve the original immutable receipt.
      return matchingCancellation(
          store.cancellation(scope, auth.actorId(), request), operation, generation, reason);
    }
  }

  private static ControlReceipt matchingCancellation(
      CancellationReceipt prior, String operation, long generation, String reason) {
    if (!prior.operationId().equals(operation)
        || prior.expectedGeneration() != generation
        || !prior.reason().equals(reason)) throw new AdmissionException("REQUEST_CONFLICT", 409);
    return cancellation(prior);
  }

  public ControlReceipt cancelQuery(Authentication auth, String space, String request) {
    return cancellation(
        store.cancellation(
            authorize(auth, space, Permission.READ),
            auth.actorId(),
            new Identity(request).value()));
  }

  public ControlReceipt revalidate(
      Authentication auth,
      String space,
      String operation,
      String request,
      String previousAttempt,
      long generation,
      String reason) {
    var scope = authorize(auth, space, Permission.MANAGE);
    new Identity(request);
    new Identity(previousAttempt);
    new Identity(operation);
    try {
      return matchingRevalidation(store.revalidation(scope, auth.actorId(), request),
          operation, previousAttempt, generation, reason);
    } catch (AdmissionException missing) {
      if (!missing.code().equals("REVALIDATION_NOT_FOUND")) throw missing;
    }
    var row = store.get(scope, operation);
    trust(space, new PackageDigest(row.digest()));
    try {
      return revalidation(
        store.revalidate(
            scope, actor(auth), request, operation, previousAttempt, generation, binding, reason));
    } catch (AdmissionException conflict) {
      if (!conflict.code().equals("REQUEST_CONFLICT")) throw conflict;
      // A retained receipt owns the server-selected binding. Replaying the same client intent
      // does not select a new policy or execute code under the old permission.
      return matchingRevalidation(store.revalidation(scope, auth.actorId(), request),
          operation, previousAttempt, generation, reason);
    }
  }

  private static ControlReceipt matchingRevalidation(RevalidationReceipt prior,
      String operation, String previousAttempt, long generation, String reason) {
    if (!prior.operationId().equals(operation) || !prior.previousAttemptId().equals(previousAttempt)
        || prior.expectedGeneration() != generation || !prior.reason().equals(reason))
      throw new AdmissionException("REQUEST_CONFLICT", 409);
    return revalidation(prior);
  }

  public ControlReceipt revalidationQuery(Authentication auth, String space, String request) {
    return revalidation(
        store.revalidation(
            authorize(auth, space, Permission.READ),
            auth.actorId(),
            new Identity(request).value()));
  }

  private Scope authorize(Authentication auth, String space, Permission permission) {
    new Identity(space);
    var scope = auth.require(space, permission, clock.instant());
    auth.require(space, Permission.READ, clock.instant());
    return scope;
  }

  private void trust(String space, PackageDigest digest) {
    if (!trusted.test(new Identity(space), Objects.requireNonNull(digest)))
      throw new AdmissionException("PLUGIN_TRUST_REQUIRED", 403);
  }

  private static AuditActor actor(Authentication auth) {
    return new AuditActor(auth.actorId(), auth.serviceActor());
  }

  private static ControlReceipt cancellation(CancellationReceipt r) {
    return new ControlReceipt(
        r.operationId(),
        r.requestId(),
        "CANCEL_ACCEPTED",
        Long.toString(r.expectedGeneration()),
        null);
  }

  private static ControlReceipt revalidation(RevalidationReceipt r) {
    return new ControlReceipt(
        r.operationId(),
        r.requestId(),
        "REVALIDATION_ACCEPTED",
        Long.toString(r.acceptedGeneration()),
        r.previousAttemptId());
  }

  private static OperationSnapshot snapshot(Installation row) {
    var status =
        switch (row.state()) {
          case UPLOADED -> OperationStatus.ACCEPTED;
          case VALIDATING -> OperationStatus.RUNNING;
          case REJECTED -> OperationStatus.FAILED;
          default -> OperationStatus.SUCCEEDED;
        };
    var errors =
        row.errorCode() == null
            ? List.<Diagnostic>of()
            : List.of(
                new Diagnostic(
                    row.errorCode(),
                    Diagnostic.Severity.ERROR,
                    Diagnostic.Phase.STATIC_INSTALL,
                    new Diagnostic.Location(null, null, null),
                    "Installation did not complete; inspect retained report and resource status",
                    null,
                    false,
                    new Identity(row.operationId())));
    return new OperationSnapshot(
        new Identity(row.spaceId()),
        new Identity(row.operationId()),
        new Identity(row.uploadId()),
        status,
        new PackageDigest(row.digest()),
        row.state(),
        new Revision(Long.toString(row.catalogGeneration())),
        errors);
  }
}
