package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.TimeDelivery.Binding;
import io.gewu.platform.control.domain.TimeDelivery.Counts;
import io.gewu.platform.control.domain.TimeDelivery.Effect;
import io.gewu.platform.control.domain.TimeDelivery.State;
import io.gewu.platform.control.domain.TimeExecution.Checkpoint;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface TimeDeliveryMapper {
  Binding binding(@Param("operation") String operation);
  int insertBinding(Binding binding);
  int insert(Effect effect);
  Effect find(@Param("operation") String operation, @Param("effectId") String effectId);
  List<Counts> counts(@Param("operation") String operation);
  String firstPending(@Param("operation") String operation);
  int deleteAcknowledgedThrough(@Param("checkpoint") Checkpoint checkpoint);
  int reserve(@Param("before") Effect before, @Param("attempt") String attempt, @Param("lease") long lease);
  int record(@Param("before") Effect before, @Param("state") State state, @Param("receipt") String receipt);
}
