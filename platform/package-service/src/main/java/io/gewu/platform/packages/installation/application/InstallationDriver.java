package io.gewu.platform.packages.installation.application;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import java.io.IOException;
import java.util.*;

/** Bounded keyset scan. A missed tick loses no responsibility; persistence is authoritative. */
public final class InstallationDriver {
  public record Observation(
      String spaceId, String operationId, boolean resourcesReleased, String reason) {}

  private final InstallationStore store;
  private final InstallationCoordinator coordinator;
  private final HostWorkspace host;
  private final int batchSize;
  private String cursor;

  public InstallationDriver(
      InstallationStore store,
      InstallationCoordinator coordinator,
      HostWorkspace host,
      int batchSize) {
    this.store = Objects.requireNonNull(store);
    this.coordinator = Objects.requireNonNull(coordinator);
    this.host = Objects.requireNonNull(host);
    if (batchSize < 1 || batchSize > 256)
      throw new IllegalArgumentException("bounded batch required");
    this.batchSize = batchSize;
  }

  public synchronized List<Observation> tick() {
    var candidates =
        store.candidates(
            host.hostId(), host.fingerprint(), coordinator.binding(), cursor, batchSize);
    var observations = new ArrayList<Observation>();
    // A committed cleanup may disappear from the database scan before its reply reaches us.
    // Reconcile bounded local handles first; they never substitute for the authority read.
    var work = new LinkedHashSet<InstallationStore.Candidate>(coordinator.pendingLocalCandidates());
    work.addAll(candidates);
    for (var candidate : work) {
      String reason;
      boolean released = false;
      try {
        var progress = coordinator.advance(candidate.scope(), candidate.operationId());
        reason = progress.reason();
        released = progress.resourcesReleased();
      } catch (AdmissionException e) {
        reason = safe(e.code());
      } catch (IOException e) {
        reason = safe(e.getMessage());
      } catch (RuntimeException e) {
        // A DB/query outcome may be unknown. Do not mutate the responsibility or leak details.
        reason = "ADVANCE_RESULT_UNKNOWN";
      }
      observations.add(
          new Observation(candidate.scope().spaceId(), candidate.operationId(), released, reason));
    }
    if (!candidates.isEmpty()) cursor = candidates.get(candidates.size() - 1).operationId();
    if (candidates.size() < batchSize) cursor = null;
    return List.copyOf(observations);
  }

  private static String safe(String code) {
    return code != null && code.matches("[A-Z][A-Z0-9_]{0,95}") ? code : "ADVANCE_RESULT_UNKNOWN";
  }
}
