package io.gewu.platform.packages.references.domain;

/** 持久 RUN 用途。目录变更不会修改这次运行保存的原验证代次和材料身份。 */
public record RunPackageReference(String referenceId,String tenantId,String orgId,String spaceId,
    String actorId,String serviceActor,String requestId,String runId,String runSpecFingerprint,String digest,
    String operatorType,long catalogGeneration,String catalogOperationId,String sourceOperationId,
    String validationAttemptId,String materialUseId,String state,String recoveryReferenceId) {}
