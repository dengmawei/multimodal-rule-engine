package io.gewu.platform.workbench.preview.persistence;

import io.gewu.platform.workbench.preview.domain.*;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface PreviewSessionMapper {
  int insert(@Param("r") PreviewSession row);
  PreviewSession request(@Param("space") String space, @Param("actor") String actor, @Param("request") String request);
  PreviewSession lockRequest(@Param("space") String space, @Param("actor") String actor, @Param("request") String request);
  PreviewSession find(@Param("id") String id);
  PreviewSession lock(@Param("id") String id);
  int update(@Param("r") PreviewSession row);
  int audit(@Param("r") PreviewSession row, @Param("actor") String actingActor, @Param("event") String event, @Param("eventId") String eventId);
  List<PreviewSession> candidates(@Param("service") String service, @Param("now") long now, @Param("after") String after, @Param("limit") int limit);
}
