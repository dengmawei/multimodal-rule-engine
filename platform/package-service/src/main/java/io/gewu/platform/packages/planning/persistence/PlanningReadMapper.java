package io.gewu.platform.packages.planning.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.planning.PlanningReadStore.Read;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface PlanningReadMapper {
  int insert(@Param("r") Read read);
  Read find(@Param("s") Scope scope, @Param("id") String readId);
  Read lock(@Param("s") Scope scope, @Param("id") String readId);
  int release(@Param("s") Scope scope, @Param("id") String readId);
  List<Read> pending(@Param("host") String hostFingerprint, @Param("after") String afterReadId,
      @Param("limit") int limit);
}
