package io.gewu.platform.control.persistence;

import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface SamplingRuleMapper {
  record Ticket(String spaceId, String requestId, String actorId, String intentBody,
                String resultBody, String settlementBody) {}

  List<String> runs(String space);
  String state(@Param("space") String space, @Param("graph") String graph);
  String byOperation(@Param("space") String space, @Param("operation") String operation);
  void ensure(@Param("space") String space, @Param("graph") String graph, @Param("body") String body);
  long lock(@Param("space") String space, @Param("graph") String graph);
  int update(@Param("space") String space, @Param("graph") String graph, @Param("operation") String operation,
             @Param("revision") long revision, @Param("body") String body);
  Ticket ticket(@Param("space") String space, @Param("request") String request);
  void reserve(Ticket ticket);
  int stage(@Param("space") String space, @Param("request") String request, @Param("body") String body);
  int finish(@Param("space") String space, @Param("request") String request, @Param("result") String result,
             @Param("proof") String proof, @Param("settlement") String settlement);
  int reject(@Param("space") String space, @Param("request") String request, @Param("result") String result);
  List<Ticket> abandoned(String space);
  List<Ticket> due(String space);
  void settled(@Param("space") String space, @Param("request") String request);
}
