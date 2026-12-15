package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.GraphActor;
import org.apache.ibatis.annotations.Param;

/** 图草稿持久化接口，各表 SQL 独立管理。 */
public interface GraphDraftMapper {
  java.util.List<io.gewu.platform.workbench.graph.domain.GraphDraftStore.Head> heads(
      @Param("who") GraphActor actor, @Param("after") String after);

  java.util.List<io.gewu.platform.workbench.graph.domain.GraphDraftStore.Summary> summaries(
      @Param("heads") java.util.List<io.gewu.platform.workbench.graph.domain.GraphDraftStore.Head> heads);

  int insertWrite(@Param("r") GraphRows.Write row);
  GraphRows.Write lockWrite(@Param("who") GraphActor who, @Param("action") String action, @Param("request") String request);
  GraphRows.Write findWrite(@Param("who") GraphActor who, @Param("action") String action, @Param("request") String request);
  int decide(@Param("r") GraphRows.Write row);
  int insertGraph(@Param("r") GraphRows.Draft row);
  int insertSnapshot(@Param("r") GraphRows.Draft row);
  int advance(@Param("r") GraphRows.Draft row, @Param("expected") String expected);
  String graphRevision(@Param("who") GraphActor actor, @Param("id") String graphId, @Param("locked") boolean locked);
  io.gewu.platform.workbench.graph.domain.PreparedGraphSnapshot snapshotContent(
      @Param("id") String graphId, @Param("revision") String revision);

  default GraphRows.Draft find(GraphActor actor, String graphId) {
    return readContent(actor, graphId, graphRevision(actor, graphId, false));
  }

  /** 更新事务只锁图头。历史快照在同一事务追加，发布后按精确修订读取。 */
  default GraphRows.Draft lock(GraphActor actor, String graphId) {
    return readContent(actor, graphId, graphRevision(actor, graphId, true));
  }

  default GraphRows.Draft snapshot(GraphActor actor, String graphId, String revision) {
    return graphRevision(actor, graphId, false) == null ? null : readContent(actor, graphId, revision);
  }

  private GraphRows.Draft readContent(GraphActor actor, String graphId, String revision) {
    if (revision == null) return null;
    var content = snapshotContent(graphId, revision);
    if (content == null) return null;
    return new GraphRows.Draft(graphId, actor.tenantId(), actor.orgId(), actor.spaceId(), revision,
        content.title(), content.graphJson(), content.editorStateJson(), content.analysisJson(), content.analysisState());
  }

  int audit(@Param("r") GraphRows.Write row, @Param("eventId") String eventId);
  int auditCount(@Param("id") String graphId);
}
