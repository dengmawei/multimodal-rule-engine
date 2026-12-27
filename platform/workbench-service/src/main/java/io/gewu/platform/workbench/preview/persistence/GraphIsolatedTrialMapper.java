package io.gewu.platform.workbench.preview.persistence;

import io.gewu.platform.workbench.graph.domain.GraphActor;
import org.apache.ibatis.annotations.Param;

public interface GraphIsolatedTrialMapper {
  String byRequest(@Param("a") GraphActor actor, @Param("id") String id, @Param("locked") boolean locked);
  String byReport(@Param("a") GraphActor actor, @Param("id") String id);
  void record(@Param("a") GraphActor actor, @Param("request") String request,
              @Param("report") String report, @Param("document") String document);
}
