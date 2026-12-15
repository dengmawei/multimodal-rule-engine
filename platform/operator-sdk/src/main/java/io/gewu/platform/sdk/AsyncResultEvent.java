package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import java.util.Objects;

/** 已保存的逻辑请求结果。续体来自开始帧，所有尝试共用同一请求身份。 */
public record AsyncResultEvent(String requestId, String operationId, Status status,
    PublicValue result, PublicValue continuation) {
  public enum Status { SUCCESS, FAILED, TIMEOUT, CANCELLED, UNKNOWN }

  public AsyncResultEvent {
    new Identity(requestId);
    new Identity(operationId);
    Objects.requireNonNull(status);
    Objects.requireNonNull(result);
    Objects.requireNonNull(continuation);
    if (status != Status.SUCCESS && result != PublicValue.NullValue.INSTANCE)
      throw new IllegalArgumentException("ASYNC_NON_SUCCESS_HAS_RESULT");
  }
}
