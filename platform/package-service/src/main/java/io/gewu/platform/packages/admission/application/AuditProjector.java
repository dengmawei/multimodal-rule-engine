package io.gewu.platform.packages.admission.application;

import io.gewu.platform.packages.admission.domain.AdmissionStore;

/**
 * Optional projection consumer. Source audit facts remain in MySQL regardless of projection health.
 */
public final class AuditProjector {
  @FunctionalInterface
  public interface Sink {
    void accept(AdmissionStore.AuditEvent event) throws Exception;
  }

  public record Result(int acknowledged, int pendingFailures) {}

  private final AdmissionStore store;

  public AuditProjector(AdmissionStore store) {
    this.store = store;
  }

  public Result deliver(int limit, Sink sink) {
    int ok = 0, failed = 0;
    for (var e : store.pendingAudit(limit))
      try {
        sink.accept(e);
        store.projected(e.eventId());
        ok++;
      } catch (Exception failure) {
        failed++;
      }
    return new Result(ok, failed);
  }
}
