package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.Identity;
import java.util.List;

/** 已验证身份的内部投影；只能由身份适配器构造，不能直接绑定浏览器请求中的身份字段。 */
public record GraphActor(
    String tenantId,
    String orgId,
    String spaceId,
    String actorId,
    String serviceActor,
    long validUntilMillis,
    boolean writable) {

  public GraphActor {
    for (String id : List.of(tenantId, orgId, spaceId, actorId, serviceActor)) {
      new Identity(id);
    }
    if (validUntilMillis <= 0) {
      throw new IllegalArgumentException("identity expiry required");
    }
  }
}
