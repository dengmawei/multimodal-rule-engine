package io.gewu.platform.packages.references.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.references.domain.RunPackageReference;
import io.gewu.platform.packages.references.domain.RecoveryPackageReference;
import org.apache.ibatis.annotations.Param;

public interface RunReferenceMapper {
  record Gate(String serviceActor,String state) {}

  int ensureGate(@Param("s") Scope scope,@Param("service") String service,@Param("id") String id);
  Gate lockGate(@Param("s") Scope scope,@Param("id") String id);
  int closeGate(@Param("s") Scope scope,@Param("service") String service,@Param("id") String id);
  RunPackageReference find(@Param("s") Scope scope,@Param("id") String id);
  RunPackageReference lock(@Param("s") Scope scope,@Param("id") String id);
  RunPackageReference byRequest(@Param("s") Scope scope,@Param("actor") String actor,@Param("request") String request);
  RunPackageReference lockRequest(@Param("s") Scope scope,@Param("actor") String actor,@Param("request") String request);
  RunPackageReference lockPackage(@Param("s") Scope scope,@Param("run") String run,@Param("digest") String digest);
  int insert(@Param("r") RunPackageReference reference);
  int release(@Param("s") Scope scope,@Param("id") String id);
  RecoveryPackageReference recovery(@Param("s") Scope scope,@Param("id") String id);
  RecoveryPackageReference lockRecovery(@Param("s") Scope scope,@Param("id") String id);
  int insertRecovery(@Param("r") RecoveryPackageReference reference);
  int releaseRecovery(@Param("s") Scope scope,@Param("id") String id);
}
