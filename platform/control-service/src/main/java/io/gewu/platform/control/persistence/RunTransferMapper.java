package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunTransfer.Scope;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 同一运行先锁控制行，再核对原命令和版本占用，决定与全组新许可同事务提交。 */
public interface RunTransferMapper {
  boolean pending(@Param("scope") Scope scope);
  String latest(@Param("partition") String partition);
  String original(@Param("partition") String partition, @Param("frame") String frame);
  List<String> originals(@Param("partition") String partition, @Param("frames") List<String> frames);
  void register(@Param("scope") Scope scope, @Param("partition") String partition,
                @Param("frame") String frame, @Param("body") String body);
  int settle(@Param("partition") String partition, @Param("frame") String frame,
             @Param("outcome") String outcome, @Param("body") String body);
  String lease(@Param("partition") String partition);
  void issue(@Param("partition") String partition, @Param("epoch") long epoch, @Param("body") String body);

  /** 仅显式绑定目标的持续告警使用。头占零号，物理行号与原批内下标、正式交付顺序相互独立。 */
  record AlarmEntry(long entryNo, String frameDigest, Integer frameOrdinal, String entryState,
                    long revisionNo, Long deliverySeq, String businessDigest, String envelopeDigest,
                    String entryBody) {}
  AlarmEntry alarmHead(@Param("partition") String partition);
  List<AlarmEntry> alarmDetails(@Param("partition") String partition, @Param("after") long after,
                                @Param("limit") int limit);
  int insertAlarmEntries(@Param("partition") String partition, @Param("entries") List<AlarmEntry> entries);
  int appendAlarmEvidence(@Param("partition") String partition, @Param("row") AlarmEntry row,
                          @Param("suffix") String suffix);
  int replaceAlarmHead(@Param("partition") String partition, @Param("previous") long previous,
                       @Param("head") AlarmEntry head);
  int decideAlarmEntries(@Param("partition") String partition, @Param("frame") String frame,
                         @Param("entries") List<AlarmEntry> entries);

  void ensure(@Param("scope") Scope scope, @Param("body") String body);
  String lock(@Param("scope") Scope scope);
  String current(@Param("scope") Scope scope);
  record Control(String space, String rules, String run, String body) {}
  List<Control> controls(@Param("scopes") List<Scope> scopes);
  int replace(@Param("scope") Scope scope, @Param("body") String body);
  String decision(@Param("scope") Scope scope, @Param("request") String request);
  boolean used(@Param("scope") Scope scope, @Param("version") String version);
  void record(@Param("scope") Scope scope, @Param("request") String request,
              @Param("version") String version, @Param("body") String body);
}
