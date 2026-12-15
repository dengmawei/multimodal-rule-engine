package io.gewu.platform.sdk;

import io.gewu.platform.contracts.PublicValue;

/** 仅登记本节点已绑定操作的参数和续体。原 Unit、截止和物理尝试身份由宿主管理。 */
@FunctionalInterface
public interface AsyncAccess {
  void request(String operationId, PublicValue parameters, PublicValue continuation);
}
