package io.gewu.platform.control.persistence;

import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 异步接管、原帧和在途尝试同属本表；写操作须在原运行行锁下执行。 */
public interface StrictAsyncMapper {
  record Fixture(String fixtureDigest,String fixtureJson) {}
  record BusinessClock(String operationId,String runScope,String fixtureDigest,Long clockMillis,boolean cancelling,String steps) {}
  Fixture fixedFixture(@Param("r") io.gewu.platform.control.domain.RunStart.Row run);
  BusinessClock debugClock(@Param("operation") String operation);
  int bindClock(BusinessClock clock);
  int writeClock(BusinessClock clock);
  int unobserved(@Param("operation") String operation);
  int cancelResult(Map<String,Object> values);
  int rebindDebugAttempt(Map<String,Object> values);
  record Entry(String operationId, String deliveryId, String stageId, String unitId, long inputSeq,
      String inputPayload, long admittedMillis, long deadlineMillis, int maxAttempts, String phase,
      String requestId, String startPayload, String startDigest, int attemptNo, String attemptId,
      String sessionId, String branchId, Long ownerEpoch, Long expiresMillis, String outcomePayload,
      String outcomeStatus, String endPayload, String endDigest) {}

  int count(@Param("operation") String operation);
  java.util.List<Entry> page(@Param("operation") String operation,@Param("offset") int offset);
  java.util.List<String> pending(@Param("operation") String operation);
  Entry head(@Param("operation") String operation,@Param("stage") String stage,@Param("unit") String unit);
  int unsettled(@Param("operation") String operation);
  Entry find(@Param("operation") String operation, @Param("delivery") String delivery);
  Entry latest(@Param("operation") String operation, @Param("stage") String stage, @Param("unit") String unit);
  Entry previous(@Param("operation") String operation, @Param("stage") String stage,
      @Param("unit") String unit, @Param("sequence") long sequence);
  int admit(Map<String,Object> values);
  int start(Map<String,Object> values);
  int protectStart(Map<String,Object> values);
  int protectResult(Map<String,Object> values);
  int reserve(Map<String,Object> values);
  int retry(Map<String,Object> values);
  int retryPhysicalTimeout(Map<String,Object> values);
  int receive(Map<String,Object> values);
  int timeout(Map<String,Object> values);
  int expireReady(Map<String,Object> values);
  int finish(Map<String,Object> values);
  int protectEnd(Map<String,Object> values);
  int mark(Map<String,Object> values);
  int protectMarker(Map<String,Object> values);
  Entry latestMarker(@Param("operation") String operation,@Param("stage") String stage,@Param("unit") String unit,
      @Param("kind") String kind);
}
