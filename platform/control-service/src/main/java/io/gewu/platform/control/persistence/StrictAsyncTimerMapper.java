package io.gewu.platform.control.persistence;

import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface StrictAsyncTimerMapper {
  int retireCancelled(@Param("op") String operation);
  record Slot(String operationId,String unitId,String timerName,long generation,String registrationDelivery,
      long dueMillis,String timerPayload,String phase,String markerDelivery,Long stateSeq,String frameDigest,String framePayload) {}
  List<Slot> active(@Param("op") String op,@Param("unit") String unit);
  Slot latest(@Param("op") String op,@Param("unit") String unit,@Param("marker") String marker);
  Slot lastFrame(@Param("op") String op,@Param("unit") String unit);
  List<Slot> effects(@Param("op") String op,@Param("unit") String unit,@Param("marker") String marker);
  List<io.gewu.platform.control.domain.StrictAsync.TimerReceipt> receipts(@Param("op") String op,
      @Param("unit") String unit,@Param("marker") String marker);
  List<Slot> protectedDebugPage(@Param("op") String op,@Param("offset") int offset);
  List<Slot> page(@Param("op") String op,@Param("offset") int offset);
  int activeCount(@Param("op") String op);
  int insert(@Param("t") Slot t);
  int retire(@Param("t") Slot t);
  int consume(@Param("t") Slot t,@Param("marker") String marker,@Param("seq") long seq,
      @Param("digest") String digest,@Param("frame") String frame);
  int confirm(@Param("t") Slot t);
}
