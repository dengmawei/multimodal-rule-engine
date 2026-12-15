package io.gewu.platform.control.persistence;


import org.apache.ibatis.annotations.Param;

public interface DebugSessionMapper {
  record Session(String sessionId, String tenantId, String orgId, String spaceId, String actorId,
      String requestId, String taskId, String fixtureDigest, String bindingJson, String fixtureJson,
      String statusJson, String pendingConfirmation, boolean cancelRequested) {}
  record Receipt(long expectedVersion, String commandKind, String statusJson) {}

  record FrameTotals(long admitted,long settled,long committed,long unconfirmed) {}
  record TimerTotals(long committed,long confirmed) {}
  FrameTotals asyncTotals(String operation);
  TimerTotals timerTotals(String operation);

  void create(Session session);
  void deadline(@Param("session") String session,@Param("request") String request,@Param("ttl") long ttl,@Param("group") String group);
  default void deadline(String session,String request,long ttl) { deadline(session,request,ttl,null); }
  Boolean expired(String session);
  java.util.List<String> overdue(String group);
  void defer(String session);
  void released(String session);
  Session find(String sessionId);
  void update(@Param("session") String session, @Param("status") String status);
  String pending(String session);
  void confirm(@Param("session") String session, @Param("proof") String proof);
  void cancel(String session);
  void ensureLock(String session);
  void recovery(@Param("session") String session,@Param("version") long version,@Param("identity") String identity);
  void completeRecovery(String session);
  void capturePending(String session);
  void captureDrained(String session);
  String lock(String session);
  Receipt receipt(@Param("session") String session, @Param("command") String command);
  void finish(@Param("session") String session, @Param("command") String command,
      @Param("expected") long expected, @Param("kind") String kind, @Param("status") String status);
}
