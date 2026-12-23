package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.GraphActor;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 与图草稿共用工作台事务，每个 XML 只操作一张表。 */
public interface GraphScenarioMapper {
  record Template(String templateId, String ownerId, String title, String state, String versions) {}
  record Command(String operationId, String fingerprint, String receipt) {}
  record Trial(String revision, String fingerprint, String reportId, boolean passed) {}

  List<Template> directory(@Param("a") GraphActor actor);
  Template published(@Param("a") GraphActor actor, @Param("id") String id);
  Template lock(@Param("a") GraphActor actor, @Param("id") String id);
  int insert(@Param("a") GraphActor actor, @Param("t") Template template);
  int update(@Param("a") GraphActor actor, @Param("t") Template template);

  int claim(@Param("a") GraphActor actor, @Param("action") String action, @Param("request") String request,
            @Param("id") String operation, @Param("hash") String hash);
  Command find(@Param("a") GraphActor actor, @Param("action") String action,
               @Param("request") String request, @Param("locked") boolean locked);
  int finish(@Param("id") String operation, @Param("receipt") String receipt);

  void recordTrial(@Param("a") GraphActor actor, @Param("graph") String graph, @Param("r") Trial trial);
  Trial trial(@Param("a") GraphActor actor, @Param("graph") String graph, @Param("locked") boolean locked);
}
