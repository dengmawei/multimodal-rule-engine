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
