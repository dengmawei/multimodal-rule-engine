package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.*;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 图保存持久化接口，各表 SQL 独立管理。包引用通过包服务确认。 */
public interface GraphSaveMapper {
  int insert(@Param("r") GraphSaveIntent row);
  GraphSaveIntent lockRequest(@Param("who") GraphActor who, @Param("request") String saveId);
  GraphSaveIntent findRequest(@Param("who") GraphActor who, @Param("request") String saveId);
  List<String> savedRequestIds(@Param("who") GraphActor actor, @Param("graph") String graph,
      @Param("revision") String revision);
  GraphSaveIntent committedMatching(@Param("who") GraphActor actor, @Param("graph") String graph,
      @Param("ids") List<String> savedIds);

  /** 先取得该图修订的成功写入记录，再验证同作用域的保存责任已经提交。 */
  default GraphSaveIntent committedForRevision(GraphActor actor, String graph, String revision) {
    var ids = savedRequestIds(actor, graph, revision);
    return ids.isEmpty() ? null : committedMatching(actor, graph, ids);
  }
  GraphSaveIntent lock(@Param("id") String id);
  GraphSaveIntent find(@Param("id") String id);
  List<String> pendingIds(@Param("service") String service, @Param("after") String after, @Param("limit") int limit);
  List<GraphSaveReference> references(@Param("id") String id);
  List<String> committedIds(@Param("r") GraphSaveIntent intent, @Param("after") String after);
  GraphSaveReference reusableIn(@Param("ids") List<String> ids, @Param("key") String bindingKey);

  /** 只复用同组织、同图和同服务已经提交的引用。按页取候选，随后一次批量查询。 */
  default GraphSaveReference reusable(GraphSaveIntent intent, String bindingKey) {
    String after = null;
    while (true) {
      var ids = committedIds(intent, after);
      if (ids.isEmpty()) return null;
      var found = reusableIn(ids, bindingKey);
      if (found != null || ids.size() < 64) return found;
      after = ids.get(ids.size() - 1);
    }
  }

  int insertReference(@Param("r") GraphSaveReference row);
  int acquire(@Param("id") String id, @Param("p") GraphReferenceProof proof);
  int close(@Param("id") String id, @Param("ref") String referenceId);
  int phase(@Param("id") String id, @Param("old") String oldPhase, @Param("next") String nextPhase, @Param("reason") String reason);
  int audit(@Param("r") GraphSaveIntent row, @Param("event") String event, @Param("detail") String detail, @Param("eventId") String eventId);
  int cancelAudit(@Param("r") GraphSaveIntent row, @Param("actor") String actor, @Param("eventId") String eventId);
}
