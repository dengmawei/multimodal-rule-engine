package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunTransfer.Scope;
import org.apache.ibatis.annotations.Param;

/** 同一运行先锁控制行，再核对原命令和版本占用，决定与全组新许可同事务提交。 */
public interface RunTransferMapper {
  void ensure(@Param("scope") Scope scope, @Param("body") String body);
  String lock(@Param("scope") Scope scope);
  int replace(@Param("scope") Scope scope, @Param("body") String body);
  String decision(@Param("scope") Scope scope, @Param("request") String request);
  boolean used(@Param("scope") Scope scope, @Param("version") String version);
  void record(@Param("scope") Scope scope, @Param("request") String request,
              @Param("version") String version, @Param("body") String body);
}
