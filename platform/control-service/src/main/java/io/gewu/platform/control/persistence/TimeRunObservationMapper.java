package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.TimeRunObservation.DiscardCount;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface TimeRunObservationMapper {
  record UnitHead(String stageId, String unitId, long stateSeq, long confirmedSeq, String pendingDeliveryId) {}
  record HeadTotals(long unitCount, long committed, long confirmed) {}
  record FrameSlice(String stageId, String unitId, long stateSeq, String progress, String timerChanges, long effects) {}

  Row scopedRun(@Param("viewer") Viewer viewer, @Param("operation") String operation);
  List<UnitHead> heads(@Param("operation") String operation, @Param("limit") int limit);
  HeadTotals totals(@Param("operation") String operation);
  List<FrameSlice> frames(@Param("operation") String operation, @Param("limit") int limit);
  List<DiscardCount> discards(@Param("operation") String operation);
}
