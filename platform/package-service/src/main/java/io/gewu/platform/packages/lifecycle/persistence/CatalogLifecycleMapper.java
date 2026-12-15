package io.gewu.platform.packages.lifecycle.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.lifecycle.domain.CatalogAction;
import org.apache.ibatis.annotations.Param;

public interface CatalogLifecycleMapper {
  CatalogAction byRequest(@Param("s") Scope scope,@Param("actor") String actor,@Param("request") String request);
  int insert(@Param("a") CatalogAction action);
  int disableCatalog(@Param("s") Scope scope,@Param("id") String catalogOperation,@Param("revision") long revision);
  int makePreviewsReadOnly(@Param("s") Scope scope,@Param("id") String catalogOperation);
}
