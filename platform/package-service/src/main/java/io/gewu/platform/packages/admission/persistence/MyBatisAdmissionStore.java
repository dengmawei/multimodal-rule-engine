package io.gewu.platform.packages.admission.persistence;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

/** Row locks serialize a responsibility; audit failure rolls back that same transaction. */
public final class MyBatisAdmissionStore implements AdmissionStore {
  private final AdmissionMapper mapper;
  private final TransactionTemplate tx;

  public MyBatisAdmissionStore(AdmissionMapper mapper, TransactionTemplate tx) {
    this.mapper = mapper;
    this.tx = tx;
  }

  private <T> T transaction(Supplier<T> work) {
    return tx.execute(status -> work.get());
  }

  private Scope scope(Admission a) {
    return new Scope(a.tenantId(), a.orgId());
  }

  private Admission required(Admission a) {
    if (a == null) throw new AdmissionException("OPERATION_NOT_FOUND", 404);
    return a;
  }

  public Admission get(Scope s, String id) {
    return required(mapper.find(s, id));
  }

  private Admission lock(Scope s, String id) {
    return required(mapper.lock(s, id));
  }

  private void audit(Admission a, String actor, String service, String event) {
    if (mapper.audit(
            new AuditEvent(
                UUID.randomUUID().toString(),
                a.tenantId(),
                a.orgId(),
                a.operationId(),
                actor,
                service,
                event,
                a.phase()))
        != 1) throw new IllegalStateException("AUDIT_NOT_PERSISTED");
  }

  public Admission begin(Admission p, String service) {
    return transaction(
        () -> {
          mapper.insert(p);
          Admission a = required(mapper.byRequest(p));
          if (!Objects.equals(a.expectedDigest(), p.expectedDigest())
              || !Objects.equals(a.expectedSize(), p.expectedSize()))
            throw new AdmissionException("REQUEST_CONFLICT", 409);
          if (a.operationId().equals(p.operationId()))
            audit(a, p.actorId(), service, "ADMISSION_ACCEPTED");
          return a;
        });
  }

  private Admission change(
      Admission a,
      String phase,
      String attempt,
      String key,
      String digest,
      Long size,
      String version,
      String etag,
      String error,
      AuditActor actor,
      String event) {
    var next =
        new Admission(
            a.operationId(),
            a.uploadId(),
            a.tenantId(),
            a.orgId(),
            a.spaceId(),
            a.actorId(),
            a.action(),
            a.requestId(),
            a.expectedDigest(),
            a.expectedSize(),
            phase,
            attempt,
            key,
            digest,
            size,
            version,
            etag,
            a.revision(),
            error);
    if (mapper.update(next) != 1) throw new AdmissionException("REVISION_CONFLICT", 409);
    audit(next, actor.actorId(), actor.serviceActor(), event);
    return get(scope(a), a.operationId());
  }

  private Admission phase(Admission a, String phase, String error, AuditActor actor, String event) {
    return change(
        a,
        phase,
        a.attemptId(),
        a.objectKey(),
        a.digest(),
        a.byteSize(),
        a.versionId(),
        a.etag(),
        error,
        actor,
        event);
  }

  public Admission claim(
      Scope s, String id, String digest, long size, String attempt, String key, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if (Admission.STORING.equals(a.phase()) || Admission.READY.equals(a.phase())) {
            if (!Objects.equals(digest, a.digest()) || !Objects.equals(size, a.byteSize()))
              throw new AdmissionException("REQUEST_CONTENT_CONFLICT", 409);
            return a;
          }
          if (!Admission.AWAITING.equals(a.phase()))
            throw new AdmissionException("TERMINAL_OPERATION", 409);
          return change(
              a,
              Admission.STORING,
              attempt,
              key,
              digest,
              size,
              null,
              null,
              null,
              actor,
              "OBJECT_WRITE_INTENT");
        });
  }

  public Admission ready(
      Scope s, String id, String attempt, String version, String etag, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if (!Objects.equals(a.attemptId(), attempt))
            throw new AdmissionException("ATTEMPT_CONFLICT", 409);
          if (Admission.READY.equals(a.phase())) return a;
          if (!Admission.STORING.equals(a.phase()))
            throw new AdmissionException("STATE_CONFLICT", 409);
          return change(
              a,
              Admission.READY,
              a.attemptId(),
              a.objectKey(),
              a.digest(),
              a.byteSize(),
              version,
              etag,
              null,
              actor,
              "MATERIAL_ACCEPTED");
        });
  }

  public Admission failInput(Scope s, String id, String code, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if (Admission.FAILED.equals(a.phase())) return a;
          if (!Admission.AWAITING.equals(a.phase())) {
            if ("CANCELLED".equals(code))
              throw new AdmissionException("RESPONSIBILITY_ACTIVE", 409);
            return a;
          }
          return phase(a, Admission.FAILED, code, actor, "ADMISSION_FAILED");
        });
  }

  /** 在原材料锁内登记真实持有者用途；同一 useId 不允许改变持有者、用途或重新激活已释放引用。 */
  public String acquire(
      Scope s, String id, String use, String holder, String purpose, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if (!Admission.READY.equals(a.phase()))
            throw new AdmissionException("MATERIAL_NOT_READY", 409);
          if (mapper.removalRequested(s,id)!=null)
            throw new AdmissionException("PACKAGE_REMOVAL_REQUESTED",409);
          var prior = mapper.findUse(s, id, use);
          if (prior != null) {
            if (prior.released()
                || !Objects.equals(prior.holderId(), holder)
                || !Objects.equals(prior.purpose(), purpose)
                || !prior.actorId().equals(actor.actorId()))
              throw new AdmissionException("USE_CONFLICT", 409);
            return use;
          }
          mapper.acquire(s, id, use, holder, purpose, actor.actorId());
          var stored = mapper.findUse(s, id, use);
          if (stored == null) throw new AdmissionException("USE_CONFLICT", 409);
          audit(a, actor.actorId(), actor.serviceActor(), "MATERIAL_USE_ACQUIRED");
          return use;
        });
  }

  public List<MaterialUse> activeUses(Scope s, String id) {
    get(s, id);
    return mapper.activeUses(s, id);
  }

  public MaterialUse materialUse(Scope s, String id, String use) {
    new io.gewu.platform.contracts.Identity(use);
    get(s, id);
    return mapper.findUse(s, id, use);
  }

  /** 释放只针对指定主体的原用途；重复释放幂等，不能用计数递减替代持有者责任。 */
  public void release(Scope s, String id, String use, AuditActor actor) {
    transaction(
        () -> {
          var a = lock(s, id);
          if (mapper.release(s, id, use, actor.actorId()) == 1)
            audit(a, actor.actorId(), actor.serviceActor(), "MATERIAL_USE_RELEASED");
          return null;
        });
  }

  public Admission cleaning(Scope s, String id, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if(mapper.removalRequested(s,id)!=null)throw new AdmissionException("PACKAGE_REMOVAL_REQUESTED",409);
          if (Admission.CLEANED.equals(a.phase()) || Admission.CLEANING.equals(a.phase())) return a;
          if (!Admission.FAILED.equals(a.phase()) || mapper.uses(s, id) != 0)
            throw new AdmissionException("RESPONSIBILITY_ACTIVE", 409);
          return phase(a, Admission.CLEANING, a.errorCode(), actor, "CLEANUP_INTENT");
        });
  }

  public Admission cleaned(Scope s, String id, AuditActor actor) {
    return transaction(
        () -> {
          var a = lock(s, id);
          if(mapper.removalRequested(s,id)!=null)throw new AdmissionException("PACKAGE_REMOVAL_REQUESTED",409);
          if (Admission.CLEANED.equals(a.phase())) return a;
          if (!Admission.CLEANING.equals(a.phase()))
            throw new AdmissionException("STATE_CONFLICT", 409);
          return phase(a, Admission.CLEANED, a.errorCode(), actor, "CLEANUP_COMPLETED");
        });
  }

  public List<AuditEvent> pendingAudit(int limit) {
    if (limit < 1 || limit > 1000)
      throw new IllegalArgumentException("bounded audit batch required");
    return mapper.pending(limit);
  }

  public void projected(String event) {
    mapper.projected(event);
  }
}
