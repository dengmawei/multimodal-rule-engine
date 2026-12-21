package io.gewu.platform.control.persistence;

import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface PointRuleMapper {
  record Ticket(String spaceId, String requestId, String actorId, String intentBody,
                String resultBody, String releaseBody) {}

  String state(@Param("space") String space, @Param("graph") String graph);
  String byOperation(@Param("space") String space, @Param("operation") String operation);
  List<String> runs(String space);
  void ensure(@Param("space") String space, @Param("graph") String graph, @Param("body") String body);
  long lock(@Param("space") String space, @Param("graph") String graph);
  int update(@Param("space") String space, @Param("graph") String graph, @Param("operation") String operation,
             @Param("revision") long revision, @Param("body") String body);
  Ticket ticket(@Param("space") String space, @Param("request") String request);
  void reserve(Ticket ticket);
  int finish(@Param("space") String space, @Param("request") String request,
             @Param("result") String result, @Param("cleanup") String cleanup);
  List<Ticket> abandoned();
  List<Ticket> due();
  void cleaned(@Param("space") String space, @Param("request") String request);
  List<String> entries(@Param("operation") String operation, @Param("after") long after);
  void append(@Param("operation") String operation, @Param("number") long number, @Param("body") String body);
}
