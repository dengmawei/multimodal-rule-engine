package io.gewu.platform.packages.admission.domain;

import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/** Each mutation atomically persists its audit intent/fact in the same local DB transaction. */
public interface AdmissionStore {
  Admission begin(Admission proposed, String serviceActor);

  Admission get(Scope scope, String operationId);

  Admission claim(
      Scope scope,
      String operationId,
      String digest,
      long size,
      String attempt,
      String objectKey,
      AuditActor actor);

  Admission ready(
      Scope scope,
      String operationId,
      String attempt,
      String version,
      String etag,
      AuditActor actor);

  Admission failInput(Scope scope, String operationId, String code, AuditActor actor);

  String acquire(
      Scope scope,
      String operationId,
      String useId,
      String holder,
      String purpose,
      AuditActor actor);

  List<MaterialUse> activeUses(Scope scope, String operationId);

  /** Exact responsibility lookup; unlike activeUses, this is not a bounded observation page. */
  MaterialUse materialUse(Scope scope, String operationId, String useId);

  void release(Scope scope, String operationId, String useId, AuditActor actor);

  Admission cleaning(Scope scope, String operationId, AuditActor actor);

  Admission cleaned(Scope scope, String operationId, AuditActor actor);

  List<AuditEvent> pendingAudit(int limit);

  void projected(String eventId);

  record AuditEvent(
      String eventId,
      String tenantId,
      String orgId,
      String operationId,
      String actorId,
      String serviceActor,
      String eventType,
      String detail) {}

  record MaterialUse(
      String useId, String actorId, String holderId, String purpose, boolean released) {}
}
