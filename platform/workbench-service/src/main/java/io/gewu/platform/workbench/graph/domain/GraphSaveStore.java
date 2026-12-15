package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.Revision;
import java.util.List;

/** 内部协调持久端口；服务恢复方法只能由拥有该责任的工作台实例调用。 */
public interface GraphSaveStore {

  GraphSaveIntent accept(
      GraphActor actor,
      String saveId,
      String graphId,
      Revision expected,
      PreparedGraphSnapshot prepared,
      List<GraphPackageBinding> bindings);

  GraphSaveIntent query(GraphActor actor, String saveId);

  GraphSaveIntent committedForRevision(GraphActor actor,String graphId,Revision revision);

  GraphSaveIntent get(String operationId, String serviceActor);

  List<String> pendingIds(String serviceActor, String afterOperationId, int limit);

  List<GraphSaveReference> references(String operationId, String serviceActor);

  void acquired(String operationId, String serviceActor, GraphReferenceProof proof);

  GraphSaveIntent commit(String operationId, String serviceActor);

  GraphSaveIntent abort(String operationId, String serviceActor, String reason);

  GraphSaveIntent cancel(GraphActor actor, String saveId);

  void closed(String operationId, String serviceActor, String referenceId, String closeState);

  GraphSaveIntent settleAbort(String operationId, String serviceActor);
}
