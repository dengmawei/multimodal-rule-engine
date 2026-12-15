package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.Revision;

/** 草稿事务端口。包引用协调和节点解析由应用层负责，不在本地事务里调用远程服务。 */
public interface GraphDraftStore {

  record Head(String graphId, String revision) {}
  record Summary(String graphId, String revision, String title, String analysisState) {}
  record Page(java.util.List<Summary> items, String nextAfter) {}

  Page directory(GraphActor actor, String after);

  GraphWriteReceipt create(GraphActor actor, String requestId, String title);

  GraphWriteReceipt save(
      GraphActor actor,
      String graphId,
      String saveId,
      Revision expected,
      PreparedGraphSnapshot prepared);

  GraphDraft get(GraphActor actor, String graphId);

  PreparedGraphSnapshot snapshot(GraphActor actor, String graphId, Revision revision);

  GraphWriteReceipt query(GraphActor actor, String action, String requestId);
}
