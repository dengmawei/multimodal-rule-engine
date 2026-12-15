package io.gewu.platform.packages.admission.domain;

/** Immutable database snapshot. READY means durable raw material, never installed/AVAILABLE. */
public record Admission(
    String operationId,
    String uploadId,
    String tenantId,
    String orgId,
    String spaceId,
    String actorId,
    String action,
    String requestId,
    String expectedDigest,
    Long expectedSize,
    String phase,
    String attemptId,
    String objectKey,
    String digest,
    Long byteSize,
    String versionId,
    String etag,
    long revision,
    String errorCode) {
  public static final String AWAITING = "AWAITING_BYTES",
      STORING = "STORING",
      READY = "READY",
      FAILED = "FAILED",
      CLEANING = "CLEANING",
      CLEANED = "CLEANED";
}
