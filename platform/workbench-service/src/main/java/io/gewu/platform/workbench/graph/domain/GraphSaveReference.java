package io.gewu.platform.workbench.graph.domain;

/** NEW 为本意图独占清理责任；REUSED 指向同图已提交历史，失败不能释放该用途。 */
public record GraphSaveReference(
    String operationId,
    String bindingKey,
    String referenceId,
    String requestId,
    String digest,
    String operatorType,
    long generation,
    String ownership,
    String state,
    String catalogOperationId,
    String sourceOperationId,
    String validationAttemptId) {

  public GraphPackageBinding binding() {
    return new GraphPackageBinding(digest, operatorType, generation);
  }
}
