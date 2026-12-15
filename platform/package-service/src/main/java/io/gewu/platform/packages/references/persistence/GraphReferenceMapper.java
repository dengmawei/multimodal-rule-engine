package io.gewu.platform.packages.references.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.references.domain.GraphPackageReference;
import org.apache.ibatis.annotations.Param;

public interface GraphReferenceMapper {
  record Gate(String serviceActor, String state) {}
  int ensureGate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String id);
  Gate lockGate(@Param("s") Scope scope, @Param("id") String id);
  int closeGate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String id);
  GraphPackageReference find(@Param("s") Scope scope, @Param("id") String id);
  GraphPackageReference lock(@Param("s") Scope scope, @Param("id") String id);
  GraphPackageReference byRequest(@Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);
  GraphPackageReference lockRequest(@Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);
  int insert(@Param("r") GraphPackageReference row);
  int release(@Param("s") Scope scope, @Param("id") String id);
}
