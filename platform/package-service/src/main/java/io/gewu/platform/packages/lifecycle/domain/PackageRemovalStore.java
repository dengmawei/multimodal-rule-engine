package io.gewu.platform.packages.lifecycle.domain;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.preview.domain.PreviewGrant;
import java.util.List;

/** 包服务内部用例端口；不向算子 SDK 暴露数据库或清理执行权。 */
public interface PackageRemovalStore {
  PackageRemoval accept(Scope scope,AuditActor actor,String request,PackageDigest digest,long generation,String reason);
  PackageRemoval get(Scope scope,String id);
  PackageRemoval byRequest(Scope scope,AuditActor actor,String request);
  List<PreviewGrant> pages(PackageRemoval row);
  List<PackageRemoval> pending(int limit);
  PackageRemoval prepareDelete(Scope scope,String id);
  PackageRemoval complete(Scope scope,String id);
  void pendingFailure(Scope scope,String id);
}
