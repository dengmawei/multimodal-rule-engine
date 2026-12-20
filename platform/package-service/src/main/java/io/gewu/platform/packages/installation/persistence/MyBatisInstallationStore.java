package io.gewu.platform.packages.installation.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.InstallReport;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.materials.PackageInventory;
import java.util.*;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Raw material lock precedes catalog lock. Both adapters share one package-service
 * datasource/transaction.
 */
public final class MyBatisInstallationStore implements InstallationStore {
  private final InstallationMapper mapper;
  private final AdmissionMapper materials;
  private final MyBatisAdmissionStore admissions;
  private final TransactionTemplate transaction;

  public MyBatisInstallationStore(
      InstallationMapper mapper, AdmissionMapper materials, TransactionTemplate transaction) {
    this.mapper = Objects.requireNonNull(mapper);
    this.materials = Objects.requireNonNull(materials);
    this.transaction = Objects.requireNonNull(transaction);
    this.admissions = new MyBatisAdmissionStore(materials, transaction);
  }

  private static Installation required(Installation value) {
    if (value == null) throw new AdmissionException("INSTALLATION_NOT_FOUND", 404);
    return value;
  }

  private static void boundedRead(String after, int limit) {
    if (after != null) new Identity(after);
    if (limit < 1 || limit > 51) throw new IllegalArgumentException("bounded read page required");
  }

  /** ????????????????????????????????????? */
  public Map<String, VersionDecision.Selection> selections(Scope scope, List<CatalogRow> rows) {
    var generations = new HashMap<String,Long>();
    var result = new HashMap<String, VersionDecision.Selection>();
    for (var row : rows) {
      if (row.state() == PackageState.AVAILABLE
          && VersionDecision.managed(new ManifestJsonCodec().read(row.manifestJson()))) {
        generations.put(row.digest(), row.catalogGeneration());
        result.put(row.digest(), VersionDecision.Selection.PENDING_REVIEW);
      }
    }
    if (generations.isEmpty()) return Map.of();
    return transaction.execute(status -> {
      var recommendations = new HashMap<String,Long>();
      for (var item : mapper.recommendations(scope)) recommendations.put(item.operatorType(), item.decisionId());
      for (var item : mapper.listings(scope, List.copyOf(generations.keySet()))) {
        if (generations.get(item.digest()) != item.catalogGeneration()) continue;
        boolean selected = Objects.equals(recommendations.get(item.operatorType()), item.recommended());
        result.put(item.digest(), item.restricted() == 1 ? VersionDecision.Selection.RESTRICTED
            : selected ? VersionDecision.Selection.RECOMMENDED : VersionDecision.Selection.LISTED);
      }
      return Map.copyOf(result);
    });
  }

  public List<CatalogRow> catalogEntries(Scope scope, String after, int limit) {
    boundedRead(after, limit);
    return List.copyOf(mapper.catalogEntries(scope, after, limit));
  }

  public List<AttemptSummary> attempts(Scope scope, String operation, String after, int limit) {
    new Identity(operation);
    boundedRead(after, limit);
    return List.copyOf(mapper.attempts(scope, operation, after, limit));
  }

  public List<Candidate> candidates(
      String host, PackageDigest fingerprint, ValidationBinding binding, String after, int limit) {
    new Identity(host);
    Objects.requireNonNull(fingerprint);
    Objects.requireNonNull(binding);
    if (after != null) new Identity(after);
    if (limit < 1 || limit > 256)
      throw new IllegalArgumentException("bounded candidate page required");
    return transaction.execute(status -> scanCandidates(host, fingerprint, binding, after, limit));
  }

  private List<Candidate> scanCandidates(String host, PackageDigest fingerprint, ValidationBinding binding,
      String after, int limit) {
    var selected = new ArrayList<Candidate>(limit);
    int pageSize = 256;

    // 每页以批量单表查询关联候选材料、尝试与取消责任。实际认领还要锁定并复核当前目录。
    while (selected.size() < limit) {
      var page = mapper.candidatePage(host, after, pageSize);
      if (page.isEmpty()) break;
      var validating = page.stream().filter(row -> row.attemptId() != null).toList();
      var attempts = new HashMap<InstallationMapper.CandidateKey, String>();
      var workspaces = new HashMap<InstallationMapper.CandidateKey, String>();
      if (!validating.isEmpty()) {
        mapper.candidateAttempts(validating).forEach(row -> attempts.put(row.key(), row.phase()));
        mapper.candidateWorkspaces(validating).forEach(row -> workspaces.put(row.key(), row.fingerprint()));
      }
      var cancellations = new HashSet<InstallationMapper.CandidateKey>();
      mapper.candidateCancellations(page).forEach(row -> cancellations.add(row.key()));

      for (var row : page) {
        boolean policy = (binding.profileDigest().value().equals(row.profileDigest())
            && binding.sdkDigest().value().equals(row.sdkDigest())
            && binding.trustPolicyDigest().value().equals(row.trustPolicyDigest()))
            || cancellations.contains(row.cancellationKey());
        String phase = attempts.get(row.attemptKey());
        String workspace = workspaces.get(row.attemptKey());
        boolean admitted = row.state().equals("UPLOADED") ? policy : phase != null
            && (fingerprint.value().equals(workspace) || (workspace == null && phase.equals("PREPARING") && policy));
        if (admitted) selected.add(new Candidate(row.tenantId(), row.orgId(), row.operationId()));
        if (selected.size() == limit) break;
      }
      if (page.size() < pageSize) break;
      after = page.get(page.size() - 1).operationId();
    }
    return List.copyOf(selected);
  }

  public Installation get(Scope scope, String operation) {
    new Identity(operation);
    return required(mapper.find(scope, operation));
  }

  public Installation catalog(Scope scope, PackageDigest digest) {
    return required(mapper.catalog(scope, digest.value()));
  }

  public Installation byRequest(Scope scope, String actor, String request) {
    new Identity(actor);
    new Identity(request);
    var alias = mapper.findAlias(scope, actor, request);
    if (alias == null) throw new AdmissionException("INSTALLATION_NOT_FOUND", 404);
    return get(scope, alias.operationId());
  }

  /** 目录按空间与精确摘要绑定。重复安装只能返回原绑定，不能绕过禁用或墓碑重新启用。 */
  public Installation accept(
      Scope scope,
      AuditActor actor,
      String request,
      String source,
      PackageDigest digest,
      ValidationBinding binding) {
    Objects.requireNonNull(scope);
    Objects.requireNonNull(actor);
    Objects.requireNonNull(digest);
    Objects.requireNonNull(binding);
    new Identity(request);
    new Identity(source);
    return transaction.execute(
        status -> {
          var material = materials.lock(scope, source);
          if (material == null) throw new AdmissionException("OPERATION_NOT_FOUND", 404);
          if (!Admission.READY.equals(material.phase()))
            throw new AdmissionException("MATERIAL_NOT_READY", 409);
          if (!digest.value().equals(material.digest()))
            throw new AdmissionException("MATERIAL_DIGEST_MISMATCH", 409);
          String operation = UUID.randomUUID().toString();
          var proposed =
              new Installation(
                  operation,
                  source,
                  material.uploadId(),
                  scope.tenantId(),
                  scope.orgId(),
                  scope.spaceId(),
                  actor.actorId(),
                  digest.value(),
                  PackageState.UPLOADED,
                  null,
                  null,
                  binding.profileDigest().value(),
                  binding.sdkDigest().value(),
                  binding.trustPolicyDigest().value(),
                  "install-" + operation,
                  null,
                  0,
                  0,
                  null,
                  null,
                  null);
          mapper.insertCatalog(proposed);
          var row = required(mapper.lockCatalog(scope, digest.value()));
          // 新上传身份、别名或不同原材料均不能绕过空间内精确摘要的移除墓碑。
          if (row.state()==PackageState.REMOVED || row.state()==PackageState.REMOVING
              || materials.removalRequested(scope,row.sourceOperationId())!=null)
            throw new AdmissionException("PACKAGE_REMOVAL_REQUESTED",409);
          var priorAlias = mapper.findAlias(scope, actor.actorId(), request);
          mapper.alias(scope, actor.actorId(), request, source, digest.value(), row.operationId());
          var alias = mapper.findAlias(scope, actor.actorId(), request);
          if (alias == null
              || !source.equals(alias.sourceOperationId())
              || !digest.value().equals(alias.digest())
              || !row.operationId().equals(alias.operationId()))
            throw new AdmissionException("REQUEST_CONFLICT", 409);
          if (operation.equals(row.operationId())) {
            admissions.acquire(
                scope, source, row.materialUseId(), row.operationId(), "INSTALL", actor);
            audit(row, actor, "INSTALL_ACCEPTED");
          } else if (priorAlias == null) {
            audit(row, actor, "INSTALL_REQUEST_LINKED");
          }
          // An existing digest keeps its state, owner, frozen validation policy and original
          // material.
          return row;
        });
  }

  public Installation claim(
      Scope scope,
      String operation,
      String host,
      String workspace,
      String attempt,
      ValidationBinding binding,
      AuditActor actor) {
    new Identity(host);
    new Identity(workspace);
    new Identity(attempt);
    Objects.requireNonNull(binding);
    Objects.requireNonNull(actor);
    return transaction.execute(
        status -> {
          var initial = get(scope, operation);
          var material = materials.lock(scope, initial.sourceOperationId());
          if (material == null || !Admission.READY.equals(material.phase()))
            throw new AdmissionException("MATERIAL_NOT_READY", 409);
          var row = required(mapper.lock(scope, operation));
          if (!binding.equals(row.binding()))
            throw new AdmissionException("VALIDATION_BINDING_MISMATCH", 409);
          if (row.state() == PackageState.VALIDATING) {
            if (!host.equals(row.ownerHostId()))
              throw new AdmissionException("VALIDATION_HOST_MISMATCH", 409);
            if (!activeAttempt(row).workspaceId().equals(workspace))
              throw new AdmissionException("VALIDATION_WORKSPACE_MISMATCH", 409);
            return row;
          }
          if (row.state() != PackageState.UPLOADED) return row;
          assertInitiator(row, actor);
          var use = materials.findUse(scope, row.sourceOperationId(), row.materialUseId());
          if (use == null
              || use.released()
              || !row.operationId().equals(use.holderId())
              || !"INSTALL".equals(use.purpose()))
            throw new AdmissionException("MATERIAL_PROTECTION_MISSING", 409);
          if (mapper.claim(scope, operation, row.revision(), host, attempt) != 1)
            throw new AdmissionException("REVISION_CONFLICT", 409);
          var started = get(scope, operation);
          if (mapper.insertAttempt(
                  started, workspace, InstallationAttempt.directoryKey(operation, attempt))
              != 1) throw new AdmissionException("VALIDATION_ATTEMPT_NOT_PERSISTED", 409);
          audit(started, actor, "INSTALL_VALIDATING");
          return started;
        });
  }

  private void audit(Installation row, AuditActor actor, String event) {
    if (materials.audit(
            new AdmissionStore.AuditEvent(
                UUID.randomUUID().toString(),
                row.tenantId(),
                row.orgId(),
                row.operationId(),
                actor.actorId(),
                actor.serviceActor(),
                event,
                row.state().name()
                    + "|attempt="
                    + (row.attemptId() == null ? "none" : row.attemptId())))
        != 1) throw new IllegalStateException("AUDIT_NOT_PERSISTED");
  }

  /** 校验报告、资源索引、目录用途和最小审计在同一事务发布；AVAILABLE 不代表验证进程资源已经释放。 */
  public Installation publish(Scope scope, Registration registration, AuditActor actor) {
    Objects.requireNonNull(registration);
    Objects.requireNonNull(actor);
    return transaction.execute(
        status -> {
          var row = lockWithMaterial(scope, registration.operationId());
          if (!row.spaceId().equals(registration.spaceId())
              || !row.sourceOperationId().equals(registration.sourceOperationId())
              || !row.digest().equals(registration.report().packageDigest().value())
              || !row.binding().equals(registration.binding()))
            throw new AdmissionException("VALIDATION_BINDING_MISMATCH", 409);
          assertAttempt(row, registration.hostId(), registration.attemptId());
          assertInitiator(row, actor);
          activeAttempt(row);
          var reports = new TransportJsonCodec();
          var manifests = new ManifestJsonCodec();
          if (row.state() == PackageState.AVAILABLE) {
            if (!reports.read(row.reportJson(), InstallReport.class).equals(registration.report())
                || !manifests.read(row.manifestJson()).equals(registration.manifest()))
              throw new AdmissionException("REGISTRATION_EVIDENCE_CONFLICT", 409);
            requireUse(row, row.catalogUseId(), "CATALOG");
            requirePackageBinding(row, registration.manifest());
            if (!readAttemptInventory(row, row.attemptId()).equals(registration.inventory()))
              throw new AdmissionException("RESOURCE_INDEX_CONFLICT", 409);
            return row;
          }
          if (row.state() != PackageState.VALIDATING)
            throw new AdmissionException("INSTALLATION_STATE_CONFLICT", 409);
          if (cancelRequested(scope, row.operationId(), row.materialUseId()))
            throw new AdmissionException("INSTALL_CANCELLATION_PENDING", 409);
          requireUse(row, row.materialUseId(), "INSTALL");
          mapper.bindPackage(
              scope,
              registration.manifest().packageId(),
              registration.manifest().packageVersion(),
              row.digest(),
              row.operationId());
          requirePackageBinding(row, registration.manifest());
          // 重验必须重新校验真实内容，但不覆盖旧页面所用的原始清单或转移原目录用途。
          String catalogUse = row.catalogUseId();
          if (catalogUse == null) {
            writeInventory(row, registration.inventory());
            catalogUse = "catalog-" + row.operationId();
            admissions.acquire(scope, row.sourceOperationId(), catalogUse, row.operationId(), "CATALOG", actor);
          } else {
            requireUse(row, catalogUse, "CATALOG");
            var original = readInventory(row);
            if (!original.manifest().equals(registration.inventory().manifest())
                || !original.entries().equals(registration.inventory().entries()))
              throw new AdmissionException("RESOURCE_INDEX_CONFLICT", 409);
          }
          var inventory = registration.inventory();
          if (mapper.insertAttemptIndex(scope, row.operationId(), row.attemptId(),
              new InstallationMapper.IndexHeader(inventory.packageDigest().value(), inventory.profileId(),
                  inventory.profileDescription(), inventory.inventoryDigest().value(), inventory.entries().size())) != 1)
            throw new AdmissionException("VALIDATION_INDEX_NOT_PERSISTED", 409);
          String report = reports.write(registration.report()),
              manifest = manifests.write(registration.manifest());
          if (report.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4 * 1024 * 1024
              || manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1024 * 1024)
            throw new AdmissionException("REGISTRATION_EVIDENCE_LIMIT", 409);
          if (mapper.publish(
                  scope,
                  row.operationId(),
                  row.revision(),
                  row.ownerHostId(),
                  row.attemptId(),
                  catalogUse,
                  report,
                  manifest)
              != 1) throw new AdmissionException("REVISION_CONFLICT", 409);
          var result = get(scope, row.operationId());
          if (mapper.finishAttempt(
                  scope,
                  row.operationId(),
                  row.attemptId(),
                  "SUCCEEDED",
                  report,
                  manifest,
                  registration.inventory().inventoryDigest().value(),
                  null)
              != 1) throw new AdmissionException("VALIDATION_ATTEMPT_NOT_PERSISTED", 409);
          audit(result, actor, "INSTALL_AVAILABLE");
          // Retain INSTALL until actual host cleanup; CATALOG already protects raw material.
          return result;
        });
  }

  /** 只有宿主确认进程与临时资源实际结束后才释放 INSTALL 用途；DISABLED 仍须完成原成功尝试的清理。 */
  public void finishCleanup(
      Scope scope, String operation, String host, String attempt, AuditActor actor) {
    transaction.executeWithoutResult(
        status -> {
          var row = lockWithMaterial(scope, operation);
          assertAttempt(row, host, attempt);
          assertInitiator(row, actor);
          var history = activeAttempt(row);
          if (row.state() != PackageState.AVAILABLE && row.state() != PackageState.DISABLED
              && row.state() != PackageState.REJECTED)
            throw new AdmissionException("INSTALLATION_STATE_CONFLICT", 409);
          if (row.catalogUseId() != null)
            requireUse(row, row.catalogUseId(), "CATALOG");
          var use = materials.findUse(scope, row.sourceOperationId(), row.materialUseId());
          if (use == null
              || !use.holderId().equals(row.operationId())
              || !use.purpose().equals("INSTALL"))
            throw new AdmissionException("MATERIAL_PROTECTION_MISSING", 409);
          if (!use.released()) {
            admissions.release(scope, row.sourceOperationId(), row.materialUseId(), actor);
            if (!materials.findUse(scope, row.sourceOperationId(), row.materialUseId()).released())
              throw new AdmissionException("MATERIAL_RELEASE_NOT_CONFIRMED", 409);
            if (mapper.cleanAttempt(scope, operation, attempt) != 1)
              throw new AdmissionException("VALIDATION_ATTEMPT_NOT_PERSISTED", 409);
            audit(row, actor, "INSTALL_VALIDATION_RESOURCES_RELEASED");
          } else if (!history.resourcesReleased()) {
            throw new AdmissionException("VALIDATION_CLEANUP_INCONSISTENT", 409);
          }
        });
  }

  public Installation reject(Scope scope, Rejection rejection, AuditActor actor) {
    return transaction.execute(
        status -> {
          var row = lockWithMaterial(scope, rejection.operationId());
          assertAttempt(row, rejection.hostId(), rejection.attemptId());
          assertInitiator(row, actor);
          activeAttempt(row);
          if (rejection.code().equals("INSTALL_CANCELLED")
              && !cancelRequested(scope, row.operationId(), row.materialUseId()))
            throw new AdmissionException("CANCELLATION_INTENT_REQUIRED", 409);
          if (!row.spaceId().equals(rejection.spaceId())
              || !row.sourceOperationId().equals(rejection.sourceOperationId())
              || !row.binding().equals(rejection.binding())
              || !row.digest().equals(rejection.report().packageDigest().value()))
            throw new AdmissionException("VALIDATION_BINDING_MISMATCH", 409);
          var codec = new TransportJsonCodec();
          if (row.state() == PackageState.REJECTED) {
            if (!row.errorCode().equals(rejection.code())
                || !codec.read(row.reportJson(), InstallReport.class).equals(rejection.report()))
              throw new AdmissionException("REGISTRATION_EVIDENCE_CONFLICT", 409);
            return row;
          }
          if (row.state() != PackageState.VALIDATING)
            throw new AdmissionException("INSTALLATION_STATE_CONFLICT", 409);
          requireUse(row, row.materialUseId(), "INSTALL");
          String report = codec.write(rejection.report());
          if (report.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4 * 1024 * 1024)
            throw new AdmissionException("REGISTRATION_EVIDENCE_LIMIT", 409);
          if (mapper.reject(
                  scope,
                  row.operationId(),
                  row.revision(),
                  row.ownerHostId(),
                  row.attemptId(),
                  report,
                  rejection.code())
              != 1) throw new AdmissionException("REVISION_CONFLICT", 409);
          var result = get(scope, row.operationId());
          if (mapper.finishAttempt(
                  scope,
                  row.operationId(),
                  row.attemptId(),
                  "REJECTED",
                  report,
                  null,
                  null,
                  rejection.code())
              != 1) throw new AdmissionException("VALIDATION_ATTEMPT_NOT_PERSISTED", 409);
          audit(result, actor, "INSTALL_REJECTED");
          return result;
        });
  }

  private Installation lockWithMaterial(Scope scope, String operation) {
    var initial = get(scope, operation);
    var material = materials.lock(scope, initial.sourceOperationId());
    if (material == null || !Admission.READY.equals(material.phase()))
      throw new AdmissionException("MATERIAL_NOT_READY", 409);
    return required(mapper.lock(scope, operation));
  }

  public RevalidationReceipt revalidation(Scope scope, String actor, String request) {
    new Identity(actor);
    new Identity(request);
    var receipt = mapper.revalidation(scope, actor, request);
    if (receipt == null) throw new AdmissionException("REVALIDATION_NOT_FOUND", 404);
    return receipt;
  }

  public CancellationReceipt cancellation(Scope scope, String actor, String request) {
    new Identity(actor);
    new Identity(request);
    var receipt = mapper.cancellation(scope, actor, request);
    if (receipt == null) throw new AdmissionException("CANCELLATION_NOT_FOUND", 404);
    return receipt;
  }

  public boolean cancelRequested(Scope scope, String operation, String use) {
    new Identity(operation);
    new Identity(use);
    return mapper.currentCancellation(scope, operation, use) != null;
  }

  public CancellationReceipt requestCancel(
      Scope scope,
      AuditActor actor,
      String request,
      String operation,
      String use,
      long generation,
      String reason) {
    var proposed =
        new CancellationReceipt(operation, use, actor.actorId(), request, generation, reason);
    return transaction.execute(
        status -> {
          var row = lockWithMaterial(scope, operation);
          var existing = mapper.lockCancellation(scope, actor.actorId(), request);
          if (existing != null) {
            if (!existing.equals(proposed)) throw new AdmissionException("REQUEST_CONFLICT", 409);
            return existing;
          }
          if (!row.materialUseId().equals(use)
              || row.catalogGeneration() != generation
              || (row.state() != PackageState.UPLOADED && row.state() != PackageState.VALIDATING))
            throw new AdmissionException("CANCELLATION_PRECONDITION", 409);
          requireUse(row, use, "INSTALL");
          if (mapper.insertCancellation(scope, proposed) != 1)
            throw new AdmissionException("CANCELLATION_NOT_PERSISTED", 409);
          audit(row, actor, "INSTALL_CANCEL_REQUESTED");
          return proposed;
        });
  }

  /** 重验先核对原尝试终结与材料释放证据，再创建新执行责任；不直接复用旧成功报告。 */
  public RevalidationReceipt revalidate(
      Scope scope,
      AuditActor actor,
      String request,
      String operation,
      String previousAttempt,
      long expectedGeneration,
      ValidationBinding binding,
      String reason) {
    new Identity(request);
    new Identity(operation);
    new Identity(previousAttempt);
    Objects.requireNonNull(actor);
    Objects.requireNonNull(binding);
    RevalidationReceipt.validateReason(reason);
    if (expectedGeneration < 0 || expectedGeneration == Long.MAX_VALUE)
      throw new IllegalArgumentException("invalid expected generation");
    return transaction.execute(
        status -> {
          var row = lockWithMaterial(scope, operation);
          // Current read after acquiring the catalog lock, not a pre-lock MVCC snapshot.
          var prior = mapper.lockRevalidation(scope, actor.actorId(), request);
          if (prior != null) {
            if (!prior.operationId().equals(operation)
                || !prior.previousAttemptId().equals(previousAttempt)
                || prior.expectedGeneration() != expectedGeneration
                || !prior.binding().equals(binding)
                || !prior.reason().equals(reason))
              throw new AdmissionException("REQUEST_CONFLICT", 409);
            return prior;
          }
          if ((row.state() != PackageState.REJECTED && row.state() != PackageState.DISABLED)
              || !previousAttempt.equals(row.attemptId())
              || row.catalogGeneration() != expectedGeneration)
            throw new AdmissionException("REVALIDATION_PRECONDITION", 409);
          if (row.catalogUseId() == null && (row.state() != PackageState.REJECTED
              || !Set.of("ENTRY_LAUNCH_FAILED", "ENTRY_TERMINATED_UNCONFIRMED", "INSTALL_CANCELLED")
              .contains(row.errorCode())))
            throw new AdmissionException("REVALIDATION_NOT_PERMITTED", 409);
          if (row.catalogUseId() != null) {
            requireUse(row, row.catalogUseId(), "CATALOG");
            readInventory(row); // 保留材料不是仅靠一个非空用途 id 宣称。
          }
          var history = activeAttempt(row);
          if (!history.resourcesReleased())
            throw new AdmissionException("VALIDATION_RESOURCES_NOT_RELEASED", 409);
          var oldUse = materials.findUse(scope, row.sourceOperationId(), row.materialUseId());
          if (oldUse == null
              || !oldUse.released()
              || !"INSTALL".equals(oldUse.purpose())
              || !operation.equals(oldUse.holderId())
              || !history.actorId().equals(oldUse.actorId()))
            throw new AdmissionException("VALIDATION_CLEANUP_INCONSISTENT", 409);
          var receipt =
              new RevalidationReceipt(
                  operation,
                  actor.actorId(),
                  request,
                  previousAttempt,
                  expectedGeneration,
                  expectedGeneration + 1,
                  "install-" + UUID.randomUUID(),
                  binding.profileDigest().value(),
                  binding.sdkDigest().value(),
                  binding.trustPolicyDigest().value(),
                  reason);
          admissions.acquire(
              scope, row.sourceOperationId(), receipt.materialUseId(), operation, "INSTALL", actor);
          if (mapper.reopen(scope, receipt, row.revision()) != 1)
            throw new AdmissionException("REVISION_CONFLICT", 409);
          if (mapper.insertRevalidation(scope, receipt) != 1)
            throw new AdmissionException("REVALIDATION_NOT_PERSISTED", 409);
          audit(get(scope, operation), actor, "INSTALL_REVALIDATION_REQUESTED");
          return receipt;
        });
  }

  public InstallationAttempt attempt(Scope scope, String operation, String attemptId) {
    new Identity(attemptId);
    get(scope, operation);
    var history = mapper.attempt(scope, operation, attemptId);
    if (history == null) throw new AdmissionException("VALIDATION_ATTEMPT_NOT_FOUND", 404);
    return history;
  }

  public InstallationAttempt beginEntry(
      Scope scope, String operation, String host, String attempt, AuditActor actor) {
    return entryPhase(scope, operation, host, attempt, actor, "PREPARING", "STARTING");
  }

  public void bindWorkspace(
      Scope scope,
      String operation,
      String host,
      String attempt,
      String workspace,
      PackageDigest fingerprint,
      AuditActor actor) {
    Objects.requireNonNull(fingerprint);
    new Identity(workspace);
    transaction.executeWithoutResult(
        status -> {
          var row = lockWithMaterial(scope, operation);
          assertAttempt(row, host, attempt);
          assertInitiator(row, actor);
          var history = activeAttempt(row);
          if (!history.workspaceId().equals(workspace))
            throw new AdmissionException("VALIDATION_WORKSPACE_MISMATCH", 409);
          String existing = mapper.workspaceFingerprint(scope, operation, attempt);
          if (existing != null) {
            if (!existing.equals(fingerprint.value()))
              throw new AdmissionException("WORKSPACE_INSTANCE_CONFLICT", 409);
            return;
          }
          if (!history.phase().equals("PREPARING") || history.resourcesReleased())
            throw new AdmissionException("WORKSPACE_BINDING_MISSING", 409);
          if (mapper.bindWorkspace(scope, operation, attempt, host, workspace, fingerprint.value())
              != 1) throw new AdmissionException("WORKSPACE_BINDING_NOT_PERSISTED", 409);
          audit(row, actor, "INSTALL_WORKSPACE_BOUND");
        });
  }

  public InstallationAttempt entryRunning(
      Scope scope, String operation, String host, String attempt, AuditActor actor) {
    return entryPhase(scope, operation, host, attempt, actor, "STARTING", "RUNNING");
  }

  private InstallationAttempt entryPhase(
      Scope scope,
      String operation,
      String host,
      String attempt,
      AuditActor actor,
      String prior,
      String next) {
    return transaction.execute(
        status -> {
          var row = lockWithMaterial(scope, operation);
          assertAttempt(row, host, attempt);
          assertInitiator(row, actor);
          if (row.state() != PackageState.VALIDATING)
            throw new AdmissionException("INSTALLATION_STATE_CONFLICT", 409);
          var history = activeAttempt(row);
          if (next.equals("STARTING") && cancelRequested(scope, operation, row.materialUseId()))
            throw new AdmissionException("INSTALL_CANCELLATION_PENDING", 409);
          if (history.phase().equals(next)
              || (next.equals("STARTING") && history.phase().equals("RUNNING"))) return history;
          if (!history.phase().equals(prior)
              || mapper.entryPhase(scope, operation, attempt, host, prior, next) != 1)
            throw new AdmissionException("VALIDATION_PHASE_CONFLICT", 409);
          audit(row, actor, "INSTALL_ENTRY_" + next);
          return attempt(scope, operation, attempt);
        });
  }

  private InstallationAttempt activeAttempt(Installation row) {
    var history = attempt(row.scope(), row.operationId(), row.attemptId());
    String outcome =
        (row.state() == PackageState.AVAILABLE || row.state() == PackageState.DISABLED)
            ? "SUCCEEDED"
            : row.state() == PackageState.REJECTED ? "REJECTED" : "ACTIVE";
    if (!history.hostId().equals(row.ownerHostId())
        || !history.materialUseId().equals(row.materialUseId())
        || !history.actorId().equals(row.actorId())
        || !history.digest().equals(row.digest())
        || !history.binding().equals(row.binding())
        || !history.outcome().equals(outcome))
      throw new AdmissionException("VALIDATION_ATTEMPT_CONFLICT", 409);
    return history;
  }

  public PackageInventory inventory(Scope scope, String operation) {
    return transaction.execute(status -> readInventory(get(scope, operation)));
  }

  /** 每个代次使用自己的校验环境重构证据；共享的只是不可变资源字节清单。 */
  public PackageInventory attemptInventory(Scope scope, String operation, String attemptId) {
    return transaction.execute(status -> readAttemptInventory(get(scope, operation), attemptId));
  }

  private PackageInventory readAttemptInventory(Installation row, String attemptId) {
    var history = attempt(row.scope(), row.operationId(), attemptId);
    var header = mapper.attemptIndex(row.scope(), row.operationId(), attemptId);
    if (header == null || !history.outcome().equals("SUCCEEDED"))
      throw new AdmissionException("VALIDATION_INDEX_NOT_FOUND", 404);
    var original = readInventory(row);
    var result = new PackageInventory(new PackageDigest(header.digest()), header.profileId(),
        header.profileDescription(), new ManifestJsonCodec().read(history.manifestJson()), original.entries());
    if (header.entryCount() != result.entries().size() || !header.digest().equals(row.digest())
        || !result.inventoryDigest().value().equals(header.inventoryDigest())
        || !header.inventoryDigest().equals(history.inventoryDigest()))
      throw new AdmissionException("VALIDATION_INDEX_CORRUPT", 409);
    return result;
  }

  private void writeInventory(Installation row, PackageInventory inventory) {
    var header =
        new InstallationMapper.IndexHeader(
            inventory.packageDigest().value(),
            inventory.profileId(),
            inventory.profileDescription(),
            inventory.inventoryDigest().value(),
            inventory.entries().size());
    if (mapper.insertIndex(row.scope(), row.operationId(), header) != 1)
      throw new AdmissionException("RESOURCE_INDEX_NOT_PERSISTED", 409);
    var rows = new ArrayList<InstallationMapper.ResourceRow>();
    for (int i = 0; i < inventory.entries().size(); i++) {
      var entry = inventory.entries().get(i);
      rows.add(
          new InstallationMapper.ResourceRow(
              i,
              entry.path().value(),
              pathDigest(entry.path().value()),
              entry.byteSize(),
              entry.digest().value()));
      if (rows.size() == 128 || i == inventory.entries().size() - 1) {
        if (mapper.insertResources(row.scope(), row.operationId(), rows) != rows.size())
          throw new AdmissionException("RESOURCE_INDEX_NOT_PERSISTED", 409);
        rows.clear();
      }
    }
  }

  private PackageInventory readInventory(Installation row) {
    var header = mapper.index(row.scope(), row.operationId());
    if (header == null) throw new AdmissionException("RESOURCE_INDEX_NOT_FOUND", 404);
    if (row.manifestJson() == null
        || !row.digest().equals(header.digest())
        || header.entryCount() < 1
        || header.entryCount() > PackageInventory.MAX_ENTRIES)
      throw new AdmissionException("RESOURCE_INDEX_CORRUPT", 409);
    var resources = mapper.resources(row.scope(), row.operationId());
    if (resources.size() != header.entryCount())
      throw new AdmissionException("RESOURCE_INDEX_CORRUPT", 409);
    var entries = new ArrayList<PackageInventory.Entry>();
    try {
      for (int i = 0; i < resources.size(); i++) {
        var resource = resources.get(i);
        if (resource.ordinalNumber() != i
            || !pathDigest(resource.pathName()).equals(resource.pathDigest()))
          throw new AdmissionException("RESOURCE_INDEX_CORRUPT", 409);
        entries.add(
            new PackageInventory.Entry(
                new PackagePath(resource.pathName()),
                resource.byteSize(),
                new PackageDigest(resource.digest())));
      }
      var inventory =
          new PackageInventory(
              new PackageDigest(header.digest()),
              header.profileId(),
              header.profileDescription(),
              new ManifestJsonCodec().read(row.manifestJson()),
              entries);
      if (!inventory.inventoryDigest().value().equals(header.inventoryDigest()))
        throw new AdmissionException("RESOURCE_INDEX_CORRUPT", 409);
      return inventory;
    } catch (IllegalArgumentException invalid) {
      throw new AdmissionException("RESOURCE_INDEX_CORRUPT", 409);
    }
  }

  private static String pathDigest(String path) {
    return PackageDigest.ofBytes(path.getBytes(java.nio.charset.StandardCharsets.UTF_8)).value();
  }

  private void requirePackageBinding(Installation row, Manifest manifest) {
    var existing =
        mapper.packageBinding(row.scope(), manifest.packageId(), manifest.packageVersion());
    if (existing == null
        || !existing.digest().equals(row.digest())
        || !existing.operationId().equals(row.operationId()))
      throw new AdmissionException("PACKAGE_VERSION_CONFLICT", 409);
  }

  private static void assertAttempt(Installation row, String host, String attempt) {
    new Identity(host);
    new Identity(attempt);
    if (!host.equals(row.ownerHostId()) || !attempt.equals(row.attemptId()))
      throw new AdmissionException("VALIDATION_BINDING_MISMATCH", 409);
  }

  private static void assertInitiator(Installation row, AuditActor actor) {
    if (!row.actorId().equals(actor.actorId()))
      throw new AdmissionException("INSTALLATION_INITIATOR_MISMATCH", 409);
  }

  private void requireUse(Installation row, String useId, String purpose) {
    var use = materials.findUse(row.scope(), row.sourceOperationId(), useId);
    if (use == null
        || use.released()
        || !use.holderId().equals(row.operationId())
        || !use.purpose().equals(purpose)
        || !("CATALOG".equals(purpose)
            ? mapper.catalogOwnerEvidence(row.scope(), row.operationId(), use.actorId())
            : use.actorId().equals(row.actorId())))
      throw new AdmissionException("MATERIAL_PROTECTION_MISSING", 409);
  }
}
