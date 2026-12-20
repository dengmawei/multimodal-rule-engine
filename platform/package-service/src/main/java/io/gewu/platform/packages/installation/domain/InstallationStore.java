package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.materials.PackageInventory;
import java.util.List;

/**
 * Package-service authority. Every mutation includes its local audit intent in the same
 * transaction.
 */
public interface InstallationStore {
  /** Bounded internal read projections; never contain host paths or plugin-owned Java objects. */
  record CatalogRow(
      String operationId,
      String digest,
      io.gewu.platform.contracts.InstallContracts.PackageState state,
      long catalogGeneration,
      String manifestJson) {}

  record AttemptSummary(
      String attemptId,
      String phase,
      String outcome,
      boolean resourcesReleased,
      String errorCode) {}

  java.util.Map<String, VersionDecision.Selection> selections(Scope scope, List<CatalogRow> rows);

  List<CatalogRow> catalogEntries(Scope scope, String afterOperation, int fetchLimit);

  List<AttemptSummary> attempts(
      Scope scope, String operationId, String afterAttempt, int fetchLimit);

  /** Internal bounded scheduling projection, never a cross-space HTTP query. */
  record Candidate(String tenantId, String orgId, String operationId) {
    public Candidate {
      new Scope(tenantId, orgId);
      new Identity(operationId);
    }

    public Scope scope() {
      return new Scope(tenantId, orgId);
    }
  }

  List<Candidate> candidates(
      String hostId,
      PackageDigest workspaceFingerprint,
      ValidationBinding binding,
      String afterOperation,
      int limit);

  Installation accept(
      Scope scope,
      AuditActor actor,
      String requestId,
      String sourceOperationId,
      PackageDigest digest,
      ValidationBinding binding);

  Installation get(Scope scope, String operationId);

  Installation byRequest(Scope scope, String actorId, String requestId);

  Installation catalog(Scope scope, PackageDigest digest);

  PackageInventory inventory(Scope scope, String operationId);

  /** 指定成功验证代次的清单证据；不返回当前环境冒充历史环境。 */
  PackageInventory attemptInventory(Scope scope, String operationId, String attemptId);

  Installation claim(
      Scope scope,
      String operationId,
      String hostId,
      String workspaceId,
      String attemptId,
      ValidationBinding binding,
      AuditActor actor);

  InstallationAttempt attempt(Scope scope, String operationId, String attemptId);

  void bindWorkspace(
      Scope scope,
      String operationId,
      String hostId,
      String attemptId,
      String workspaceId,
      PackageDigest fingerprint,
      AuditActor actor);

  InstallationAttempt beginEntry(
      Scope scope, String operationId, String hostId, String attemptId, AuditActor actor);

  InstallationAttempt entryRunning(
      Scope scope, String operationId, String hostId, String attemptId, AuditActor actor);

  RevalidationReceipt revalidate(
      Scope scope,
      AuditActor actor,
      String requestId,
      String operationId,
      String previousAttemptId,
      long expectedGeneration,
      ValidationBinding binding,
      String reason);

  RevalidationReceipt revalidation(Scope scope, String actorId, String requestId);

  CancellationReceipt requestCancel(
      Scope scope,
      AuditActor actor,
      String requestId,
      String operationId,
      String materialUseId,
      long expectedGeneration,
      String reason);

  CancellationReceipt cancellation(Scope scope, String actorId, String requestId);

  boolean cancelRequested(Scope scope, String operationId, String materialUseId);

  Installation publish(Scope scope, Registration registration, AuditActor actor);

  Installation reject(Scope scope, Rejection rejection, AuditActor actor);

  /**
   * Host calls only after terminated process resources and prepared material were actually closed.
   */
  void finishCleanup(
      Scope scope, String operationId, String hostId, String attemptId, AuditActor actor);
}
