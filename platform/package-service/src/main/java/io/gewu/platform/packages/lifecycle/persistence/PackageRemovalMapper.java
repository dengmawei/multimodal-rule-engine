package io.gewu.platform.packages.lifecycle.persistence;

import io.gewu.platform.packages.lifecycle.domain.PackageRemoval;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.preview.domain.PreviewGrant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 原材料锁是用途登记和移除门的共同串行点，所有业务 SQL 在 XML。 */
public interface PackageRemovalMapper {
  PackageRemoval find(@Param("s") Scope s,@Param("id") String id);
  PackageRemoval lock(@Param("s") Scope s,@Param("id") String id);
  PackageRemoval byRequest(@Param("s") Scope s,@Param("actor") String actor,@Param("request") String request);
  PackageRemoval byCatalog(@Param("s") Scope s,@Param("id") String id);
  int insert(@Param("r") PackageRemoval row);
  int fenceCatalog(@Param("s") Scope s,@Param("id") String id,@Param("revision") long revision);
  int revokePages(@Param("s") Scope s,@Param("id") String id);
  List<PreviewGrant> pages(@Param("s") Scope s,@Param("id") String id,@Param("limit") int limit);
  int pendingAttempts(@Param("s") Scope s,@Param("id") String id);
  int pendingPages(@Param("s") Scope s,@Param("id") String id);
  int otherUses(@Param("s") Scope s,@Param("id") String id,@Param("catalogUse") String catalogUse);
  int materialPhase(@Param("s") Scope s,@Param("id") String id,@Param("prior") String prior,@Param("next") String next);
  int catalogPhase(@Param("s") Scope s,@Param("id") String id,@Param("next") String next);
  int phase(@Param("s") Scope s,@Param("id") String id,@Param("prior") String prior,@Param("next") String next);
  int error(@Param("s") Scope s,@Param("id") String id,@Param("code") String code);
  List<PackageRemoval> pending(@Param("limit") int limit);
}
