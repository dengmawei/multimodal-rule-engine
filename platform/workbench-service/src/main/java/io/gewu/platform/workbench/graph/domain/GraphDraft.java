package io.gewu.platform.workbench.graph.domain;

/** 当前草稿投影；运行任务未来必须绑定不可变快照，不能跟随此指针自动改图。 */
public record GraphDraft(
    String graphId,
    String tenantId,
    String orgId,
    String spaceId,
    String revision,
    PreparedGraphSnapshot snapshot) {}
