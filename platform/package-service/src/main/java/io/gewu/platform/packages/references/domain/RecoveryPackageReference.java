package io.gewu.platform.packages.references.domain;

/** 停止检查点独立持有原材料。已释放记录仍保留原绑定以处理迟到的重试。 */
public record RecoveryPackageReference(String referenceId,String tenantId,String orgId,String spaceId,String actorId,
    String serviceActor,String checkpointId,String parentReferenceId,String runId,String runSpecFingerprint,
    String digest,String operatorType,long catalogGeneration,String sourceOperationId,String validationAttemptId,
    String materialUseId,String state) {}
