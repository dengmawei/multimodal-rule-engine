package io.gewu.platform.packages.preview.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.preview.domain.*;
import org.apache.ibatis.annotations.Param;

/** SQL exclusively in PreviewGrantMapper.xml. No authority exposed to plugin SDK. */
public interface PreviewGrantMapper {
  int ensureGate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String grantId);
  String lockGate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String grantId);
  String gate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String grantId);
  int closeGate(@Param("s") Scope scope, @Param("service") String service, @Param("id") String grantId);
  int insert(@Param("g") PreviewGrant grant);
  PreviewGrant find(@Param("s") Scope scope, @Param("id") String grantId);
  PreviewGrant locate(@Param("space") String spaceId, @Param("id") String grantId);
  PreviewGrant lock(@Param("s") Scope scope, @Param("id") String grantId);
  PreviewGrant byRequest(@Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);
  int state(@Param("s") Scope scope, @Param("id") String grantId, @Param("prior") String prior, @Param("next") String next);
  int insertRead(@Param("s") Scope scope, @Param("r") PreviewRead read);
  PreviewRead read(@Param("s") Scope scope, @Param("id") String grantId, @Param("read") String readId);
  java.util.List<PreviewRead> pendingReads(@Param("s") Scope scope, @Param("id") String grantId,
      @Param("host") String fingerprint, @Param("limit") int limit);
  String activeRead(@Param("s") Scope scope, @Param("id") String grantId);
  int endRead(@Param("s") Scope scope, @Param("id") String grantId, @Param("read") String readId);
}
