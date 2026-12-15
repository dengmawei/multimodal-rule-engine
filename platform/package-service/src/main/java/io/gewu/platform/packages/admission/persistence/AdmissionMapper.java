package io.gewu.platform.packages.admission.persistence;

import io.gewu.platform.packages.admission.domain.Admission;
import io.gewu.platform.packages.admission.domain.AdmissionStore.AuditEvent;
import io.gewu.platform.packages.admission.domain.AdmissionStore.MaterialUse;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** All SQL belongs to AdmissionMapper.xml. */
public interface AdmissionMapper {
  int insert(@Param("a") Admission a);

  Admission byRequest(@Param("a") Admission a);

  Admission find(@Param("s") Scope s, @Param("id") String id);

  Admission lock(@Param("s") Scope s, @Param("id") String id);

  int update(@Param("a") Admission a);

  int audit(@Param("e") AuditEvent event);

  int acquire(
      @Param("s") Scope s,
      @Param("id") String id,
      @Param("use") String use,
      @Param("holder") String holder,
      @Param("purpose") String purpose,
      @Param("actor") String actor);

  /** 调用方持有原材料锁，只有精确匹配且仍有效的父 RUN 才可派生短读用途。 */
  int acquireRunRead(@Param("s") Scope s, @Param("id") String id, @Param("use") String use,
      @Param("actor") String actor, @Param("parentUse") String parentUse, @Param("run") String run,
      @Param("parentActor") String parentActor);

  int acquireRecovery(@Param("s") Scope s,@Param("id") String id,@Param("use") String use,
      @Param("checkpoint") String checkpointId,@Param("parentUse") String parentUse,@Param("run") String run,
      @Param("parentActor") String parentActor);

  int acquireRunFromRecovery(@Param("s") Scope s,@Param("id") String id,@Param("use") String use,
      @Param("run") String run,@Param("actor") String actor,@Param("parentUse") String parentUse,
      @Param("checkpoint") String checkpointId,@Param("parentActor") String parentActor);

  MaterialUse findUse(@Param("s") Scope s, @Param("id") String id, @Param("use") String use);
  MaterialUse lockUse(@Param("s") Scope s,@Param("id") String id,@Param("use") String use);

  List<MaterialUse> activeUses(@Param("s") Scope s, @Param("id") String id);

  int release(
      @Param("s") Scope s,
      @Param("id") String id,
      @Param("use") String use,
      @Param("actor") String actor);

  int uses(@Param("s") Scope s, @Param("id") String id);

  /** 当前读；调用方已持有原材料锁，不能使用可能过期的事务快照判断移除门。 */
  String removalRequested(@Param("s") Scope s, @Param("id") String id);

  List<AuditEvent> pending(@Param("limit") int limit);

  int projected(@Param("id") String id);
}
