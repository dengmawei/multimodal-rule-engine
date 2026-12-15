package io.gewu.platform.workbench.graph.domain;

/**
 * 已持久裁决的收据。CONFLICT 的 observedRevision 固定为裁决时所见版本；不在查询时替换为最新版本。
 * resultRevision 仅 CREATED/SAVED 有值，保存成功不代表可执行或包已安装。
 */
public record GraphWriteReceipt(
    String operationId,
    String graphId,
    String actorId,
    String action,
    String requestId,
    String requestFingerprint,
    String outcome,
    String expectedRevision,
    String observedRevision,
    String resultRevision) {}
