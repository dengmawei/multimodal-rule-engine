package io.gewu.platform.packages.preview.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.Installation;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.preview.domain.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** One transaction owns grant, material use and audit. Open/read lock close gate before material/catalog/grant. */
public final class MyBatisPreviewGrantStore implements PreviewGrantStore {
  private final PreviewGrantMapper mapper;
  private final InstallationMapper catalog;
  private final AdmissionMapper materials;
  private final TransactionTemplate tx;
  private final java.time.Clock clock;

  public MyBatisPreviewGrantStore(PreviewGrantMapper mapper, InstallationMapper catalog,
      AdmissionMapper materials, TransactionTemplate tx) {
    this(mapper, catalog, materials, tx, java.time.Clock.systemUTC());
  }
  public MyBatisPreviewGrantStore(PreviewGrantMapper mapper, InstallationMapper catalog,
      AdmissionMapper materials, TransactionTemplate tx, java.time.Clock clock) {
    this.mapper = mapper; this.catalog = catalog; this.materials = materials; this.tx = tx;
    this.clock = Objects.requireNonNull(clock);
  }
  private <T> T transaction(Supplier<T> work) { return tx.execute(status -> work.get()); }
  private static AdmissionException error(String code) { return new AdmissionException(code, 409); }
  private static <T> T found(T row, String code) {
    if (row == null) throw new AdmissionException(code, 404);
    return row;
  }
  private static void holder(PreviewGrant g, AuditActor actor) {
    if (!g.actorId().equals(actor.actorId()) || !g.serviceActor().equals(actor.serviceActor()))
      throw new AdmissionException("PREVIEW_HOLDER_MISMATCH", 403);
  }
  public PreviewGrant get(Scope s, String id) {
    new Identity(id); return found(mapper.find(s, id), "PREVIEW_NOT_FOUND");
  }
  public PreviewGrant locate(String space, String id) {
    new Identity(space); new Identity(id);
    return found(mapper.locate(space, id), "PREVIEW_NOT_FOUND");
  }
  private String lockGate(Scope scope, String service, String id) {
    new Identity(service); new Identity(id);
    mapper.ensureGate(scope, service, id);
    return found(mapper.lockGate(scope, service, id), "PREVIEW_GATE_NOT_FOUND");
  }
  public boolean closeRequested(Scope scope, String service, String id) {
    new Identity(service); new Identity(id);
    return "CLOSE_REQUESTED".equals(mapper.gate(scope, service, id));
  }
  public void requestClose(Scope scope, String service, String id) {
    transaction(() -> {
      String state = lockGate(scope, service, id);
      var grant = mapper.find(scope, id);
      if (grant != null && !grant.serviceActor().equals(service))
        throw new AdmissionException("PREVIEW_HOLDER_MISMATCH", 403);
      if (!state.equals("CLOSE_REQUESTED")) {
        if (mapper.closeGate(scope, service, id) != 1) throw error("PREVIEW_WRITE_CONFLICT");
        // The verified service acts in its own name, including when no user grant exists yet.
        if (materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(), scope.tenantId(),
            scope.orgId(), id, service, null, "PREVIEW_CLOSE_REQUESTED", id)) != 1)
          throw new IllegalStateException("AUDIT_NOT_PERSISTED");
      }
      return null;
    });
  }
  public PreviewGrant byRequest(Scope s, AuditActor actor, String request) {
    new Identity(request);
    var row = mapper.byRequest(s, actor.actorId(), request);
    if (row != null) holder(row, actor);
    return row;
  }
  private PreviewGrant replay(PreviewGrant row, AuditActor actor, Open request) {
    holder(row, actor);
    if (!row.grantId().equals(request.grantId()) || !row.sessionId().equals(request.sessionId())
        || !row.pageInstanceId().equals(request.pageInstanceId()) || !row.digest().equals(request.digest())
        || row.catalogGeneration() != request.catalogGeneration()) throw error("REQUEST_CONFLICT");
    return row;
  }
  /** 材料与目录锁内裁决新增页面用途，防止禁用或移除已经生效后仍接纳新页面。 */
  public PreviewGrant open(Scope s, AuditActor actor, Open request, String tokenHash,
      boolean readOnly, long expiresAtMillis, long nowMillis) {
    Objects.requireNonNull(actor.serviceActor(), "authenticated holder service required");
    new PackageDigest(tokenHash);
    try {
      return transaction(() -> {
        if (lockGate(s, actor.serviceActor(), request.grantId()).equals("CLOSE_REQUESTED")) throw error("PREVIEW_CLOSED");
        var prior = byRequest(s, actor, request.requestId());
        if (prior != null) return replay(prior, actor, request);
        if (nowMillis < 0 || expiresAtMillis <= nowMillis) throw error("PREVIEW_EXPIRED");
        var snapshot = found(catalog.catalog(s, request.digest()), "CATALOG_NOT_FOUND");
        var source = found(materials.lock(s, snapshot.sourceOperationId()), "OPERATION_NOT_FOUND");
        var installed = found(catalog.lockCatalog(s, request.digest()), "CATALOG_NOT_FOUND");
        // A locking read after acquiring the shared material lock sees concurrent acceptance.
        var sameId = mapper.lock(s, request.grantId());
        if (sameId != null) {
          if (!sameId.requestId().equals(request.requestId())) throw error("REQUEST_CONFLICT");
          return replay(sameId, actor, request);
        }
        if (expiresAtMillis <= Math.max(nowMillis, clock.millis())) throw error("PREVIEW_EXPIRED");
        if (installed.state() != PackageState.AVAILABLE) throw error("CATALOG_NOT_AVAILABLE");
        if (installed.catalogGeneration() != request.catalogGeneration()) throw error("CATALOG_GENERATION_CONFLICT");
        if (!Admission.READY.equals(source.phase()) || !source.digest().equals(installed.digest())
            || !source.operationId().equals(installed.sourceOperationId())) throw error("MATERIAL_NOT_READY");
        var manifest = new ManifestJsonCodec().read(installed.manifestJson());
        if (!"PACKAGE_PREVIEW_V1".equals(manifest.frontend().previewContextProfile())) throw error("PREVIEW_PROFILE_REQUIRED");
        var row = new PreviewGrant(request.grantId(), s.tenantId(), s.orgId(), s.spaceId(),
            actor.actorId(), actor.serviceActor(), request.requestId(), request.sessionId(), request.pageInstanceId(),
            installed.operationId(), source.operationId(), installed.digest(), installed.catalogGeneration(),
            UUID.randomUUID().toString(), tokenHash, expiresAtMillis, readOnly, "ACTIVE");
        if (mapper.insert(row) != 1) throw error("PREVIEW_WRITE_CONFLICT");
        acquire(row, row.materialUseId(), "PAGE_PREVIEW");
        audit(row, "PREVIEW_OPENED");
        return row;
      });
    } catch (DuplicateKeyException conflict) {
      // Transaction rolled back; resolve the original request, never hide a different payload.
      var prior = byRequest(s, actor, request.requestId());
      if (prior != null) return replay(prior, actor, request);
      throw error("REQUEST_CONFLICT");
    }
  }
  private PreviewGrant lock(Scope s, String id) {
    var snapshot = get(s, id);
    found(materials.lock(s, snapshot.sourceOperationId()), "OPERATION_NOT_FOUND");
    found(catalog.lockCatalog(s, snapshot.digest()), "CATALOG_NOT_FOUND");
    return found(mapper.lock(s, id), "PREVIEW_NOT_FOUND");
  }
  public PreviewGrant revoke(Scope s, String id, AuditActor actor) {
    return transaction(() -> {
      var row = lock(s, id); holder(row, actor);
      if (row.state().equals("ACTIVE")) {
        if (mapper.state(s, id, "ACTIVE", "REVOKED") != 1) throw error("PREVIEW_WRITE_CONFLICT");
        audit(row, "PREVIEW_REVOKED");
      }
      return get(s, id);
    });
  }
  /** 只有关闭门已生效且没有未完成读取时才释放页面用途；不依赖页面数量或 TTL 猜测结束。 */
  public PreviewGrant release(Scope s, String id, AuditActor actor) {
    return transaction(() -> {
      var row = lock(s, id); holder(row, actor);
      if (row.state().equals("RELEASED")) return row;
      if (!row.state().equals("REVOKED")) throw error("PREVIEW_NOT_REVOKED");
      if (mapper.activeRead(s, id) != null) throw error("RESOURCE_READ_ACTIVE");
      releaseUse(row, row.materialUseId());
      if (mapper.state(s, id, "REVOKED", "RELEASED") != 1) throw error("PREVIEW_WRITE_CONFLICT");
      audit(row, "PREVIEW_RELEASED");
      return get(s, id);
    });
  }
  /** 每次真实资源读取独立登记责任；授权过期不等于已经结束的流，必须等待实际关闭才能释放。 */
  public PreviewRead beginRead(Scope s, String id, String readId, String tokenHash,
      PreviewRead.Owner owner, long nowMillis) {
    new Identity(readId); new PackageDigest(tokenHash); Objects.requireNonNull(owner);
    return transaction(() -> {
      var snapshot = get(s, id);
      if (lockGate(s, snapshot.serviceActor(), id).equals("CLOSE_REQUESTED")) throw error("PREVIEW_CLOSED");
      var row = lock(s, id);
      if (!MessageDigest.isEqual(row.tokenHash().getBytes(StandardCharsets.US_ASCII),
          tokenHash.getBytes(StandardCharsets.US_ASCII)))
        throw new AdmissionException("RESOURCE_CREDENTIAL_INVALID", 403);
      if (!row.state().equals("ACTIVE")) throw error("PREVIEW_NOT_ACTIVE");
      if (nowMillis < 0 || Math.max(nowMillis, clock.millis()) >= row.expiresAtMillis()) throw error("PREVIEW_EXPIRED");
      var installed = catalog.lockCatalog(s, row.digest());
      // 只读旧页可跨重验周期读原始资源；这不授予新页面或重新变为可写的权限。
      boolean retainedRead = row.readOnly() && installed.catalogUseId() != null
          && installed.manifestJson() != null
          && (installed.state() == PackageState.UPLOADED || installed.state() == PackageState.VALIDATING
              || installed.state() == PackageState.REJECTED);
      if (retainedRead) {
        var use = materials.findUse(s, installed.sourceOperationId(), installed.catalogUseId());
        if (use == null || use.released() || !use.purpose().equals("CATALOG")
            || !use.holderId().equals(installed.operationId())
            || !catalog.catalogOwnerEvidence(s, installed.operationId(), use.actorId()))
          throw error("MATERIAL_PROTECTION_MISSING");
      }
      if (installed.state() != PackageState.AVAILABLE && installed.state() != PackageState.DISABLED && !retainedRead)
        throw error("CATALOG_NOT_AVAILABLE");
      if (!installed.operationId().equals(row.operationId()) || !installed.sourceOperationId().equals(row.sourceOperationId()))
        throw error("CATALOG_BINDING_CHANGED");
      // A reused read id must never authorize a second simultaneous read of the same responsibility.
      if (mapper.read(s, id, readId) != null) throw error("READ_ID_REUSED");
      var read = new PreviewRead(readId, id, UUID.randomUUID().toString(), owner.hostFingerprint(),
          owner.processId(), owner.processStart(), "READING");
      if (mapper.insertRead(s, read) != 1) throw error("PREVIEW_WRITE_CONFLICT");
      acquire(row, read.materialUseId(), "RESOURCE_READ");
      audit(row, "PREVIEW_READ_STARTED");
      return read;
    });
  }
  public PreviewRead read(Scope s, String id, String readId) {
    get(s, id); new Identity(readId);
    return found(mapper.read(s, id, readId), "PREVIEW_READ_NOT_FOUND");
  }
  public List<PreviewRead> pendingReads(Scope scope, String id, String hostFingerprint, int limit) {
    get(scope, id); new PackageDigest(hostFingerprint);
    if (limit < 1 || limit > 256) throw new IllegalArgumentException("bounded read recovery batch required");
    return mapper.pendingReads(scope, id, hostFingerprint, limit);
  }
  public PreviewRead endRead(Scope s, String id, String readId, PreviewRead.Owner owner) {
    return transaction(() -> {
      var row = lock(s, id);
      var read = read(s, id, readId);
      if (!read.owner().equals(owner)) throw error("READ_OWNER_CONFLICT");
      if (read.state().equals("ENDED")) return read;
      releaseUse(row, read.materialUseId());
      if (mapper.endRead(s, id, readId) != 1) throw error("PREVIEW_WRITE_CONFLICT");
      audit(row, "PREVIEW_READ_ENDED");
      return read(s, id, readId);
    });
  }
  private void acquire(PreviewGrant row, String use, String purpose) {
    if (materials.acquire(row.scope(), row.sourceOperationId(), use, row.grantId(), purpose, row.actorId()) != 1)
      throw error("USE_CONFLICT");
  }
  private void releaseUse(PreviewGrant row, String use) {
    if (materials.release(row.scope(), row.sourceOperationId(), use, row.actorId()) != 1)
      throw error("USE_CONFLICT");
  }
  private void audit(PreviewGrant row, String event) {
    if (materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(), row.tenantId(),
        row.orgId(), row.sourceOperationId(), row.actorId(), row.serviceActor(), event, row.grantId())) != 1)
      throw new IllegalStateException("AUDIT_NOT_PERSISTED");
  }
}
