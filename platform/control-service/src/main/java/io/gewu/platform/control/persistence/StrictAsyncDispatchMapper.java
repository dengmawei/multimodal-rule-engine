package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.StrictAsync.Ticket;
import org.apache.ibatis.annotations.Param;

public interface StrictAsyncDispatchMapper {
  Ticket next(@Param("group") String group,@Param("actor") String actor,@Param("now") long now);
  int insert(@Param("t") Ticket t);
  int reserve(@Param("t") Ticket t,@Param("now") long now,@Param("until") long until,@Param("lease") String lease);
  boolean held(@Param("t") Ticket t,@Param("now") long now,@Param("lease") String lease);
  int defer(@Param("t") Ticket t,@Param("lease") String lease,@Param("until") long until);
  int finish(@Param("t") Ticket t,@Param("lease") String lease);
  int releaseCompleted(@Param("op") String operation,@Param("delivery") String delivery);
}
