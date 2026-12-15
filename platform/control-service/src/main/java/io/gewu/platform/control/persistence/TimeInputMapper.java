package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.InputProgress.Binding;
import io.gewu.platform.control.domain.InputProgress.Cursor;
import io.gewu.platform.control.domain.InputProgress.Material;
import io.gewu.platform.control.domain.InputProgress.RangeRow;
import io.gewu.platform.control.domain.InputProgress.Discarded;
import io.gewu.platform.control.domain.InputProgress.DiscardCount;
import io.gewu.platform.control.domain.InputProgress.PolicyRow;
import io.gewu.platform.control.domain.InputProgress.RetentionLane;
import io.gewu.platform.control.domain.InputProgress.SourceRevision;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface TimeInputMapper {
  record SourceSegmentSeal(String operationId, String laneId, long endPosition, String prefixDigest) {}

  List<Material> pendingHeads(@Param("operation") String operation, @Param("lanes") List<Cursor> lanes);
  List<Material> recoveryInputs(@Param("operation") String operation, @Param("limit") int limit);
  List<String> discardedInputs(@Param("operation") String operation, @Param("limit") int limit);
  int removeDiscarded(@Param("operation") String operation, @Param("deliveries") List<String> deliveries);
  RangeRow analysisRange(@Param("operation") String operation);
  int insertAnalysisRange(RangeRow range);
  int insertDiscard(Discarded discard);
  Long maximumObservation(@Param("operation") String operation);
  int observe(@Param("operation") String operation, @Param("millis") long millis);
  Binding binding(@Param("operation") String operation);

  int insertBinding(Binding binding);

  int advanceSafeWatermark(@Param("binding") Binding binding, @Param("watermark") Long watermark);

  List<Cursor> lanes(@Param("operation") String operation);

  Cursor lane(@Param("operation") String operation, @Param("laneId") String laneId);

  int insertLane(Cursor lane);

  int advanceAdmission(@Param("before") Cursor before, @Param("after") Cursor after);

  int advanceSettlement(@Param("before") Cursor before, @Param("after") Cursor after);

  Material material(@Param("operation") String operation, @Param("deliveryId") String deliveryId);

  List<Material> materialsByDelivery(@Param("operation") String operation, @Param("ids") List<String> ids);

  Material materialAt(@Param("operation") String operation, @Param("laneId") String laneId,
      @Param("sequence") long sequence);

  Material materialForEvent(@Param("operation") String operation, @Param("eventId") String eventId);

  List<String> boundEventIds(@Param("operation") String operation, @Param("ids") List<String> ids);

  int insertMaterial(Material material);
  int insertMaterials(@Param("materials") List<Material> materials);

  SourceRevision sourceRevision(@Param("operation") String operation, @Param("key") String key);
  int insertSourceRevision(SourceRevision revision);
  int advanceSourceRevision(@Param("before") SourceRevision before, @Param("nextRevision") long nextRevision);

  PolicyRow continuousPolicy(@Param("operation") String operation);
  int insertContinuousPolicy(PolicyRow policy);
  Integer kafkaSourceKeyLimit(@Param("operation") String operation);
  int insertKafkaSourceKeyLimit(@Param("operation") String operation, @Param("limit") int limit);
  List<RetentionLane> retentionLanes(@Param("operation") String operation);
  int insertRetentionLane(RetentionLane lane);
  int advanceAdmittedPrefix(@Param("before") RetentionLane before, @Param("next") String next);
  int releaseSourcePrefix(@Param("before") RetentionLane before, @Param("through") long through,
      @Param("prefix") String prefix);
  int insertSourceSegmentSeals(@Param("seals") List<SourceSegmentSeal> seals);
  String sourceSegmentSeal(@Param("operation") String operation, @Param("laneId") String laneId,
      @Param("end") long end);
  int deleteSourceSegmentSealsThrough(@Param("operation") String operation, @Param("laneId") String laneId,
      @Param("end") long end);
  List<Material> sourceSegment(@Param("operation") String operation, @Param("laneId") String laneId,
      @Param("after") long after, @Param("last") long last, @Param("limit") int limit);
  int deleteSourceSegment(@Param("operation") String operation, @Param("laneId") String laneId,
      @Param("after") long after, @Param("last") long last);
  boolean knownSourceKey(@Param("operation") String operation, @Param("key") String key);
  List<String> knownSourceKeys(@Param("operation") String operation, @Param("keys") List<String> keys);
  int sourceKeyCount(@Param("operation") String operation);
  int insertSourceKey(@Param("operation") String operation, @Param("key") String key);
  int insertSourceKeys(@Param("operation") String operation, @Param("keys") List<String> keys);
  int countContinuousDiscard(@Param("operation") String operation, @Param("reason") String reason);
  List<DiscardCount> continuousDiscards(@Param("operation") String operation);
}
