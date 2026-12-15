package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import java.time.Instant;

/** 一次物理尝试的只读视图。资源读取由宿主核对本次授权、固定版本、截止与取消状态。 */
public interface AsyncWorkContext {
  String requestId();
  String attemptId();
  Instant deadline();
  boolean cancelled();

  default PublicValue read(Identity resourceId, PublicValue parameters) throws Exception {
    throw new UnsupportedOperationException("ASYNC_READ_RESOURCE_UNAVAILABLE");
  }
}
