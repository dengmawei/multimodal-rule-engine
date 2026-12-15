package io.gewu.examples.devicearea;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.AsyncWorkContext;
import io.gewu.platform.sdk.PackageAsyncExecutor;

/** 仅使用本次物理尝试被授权的只读资源；访问凭据、网络连接与超时均由宿主管理。 */
public final class DeviceAreaExecutor implements PackageAsyncExecutor {
  @Override
  public PublicValue execute(PublicValue parameters, AsyncWorkContext work) throws Exception {
    return work.read(DeviceAreaPlanner.RESOURCE, parameters);
  }
}
