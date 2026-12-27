package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.Map;

/**
 * Host implementation required. This interface neither implements a Worker nor grants execution
 * rights.
 */
public interface OperatorContext {
  Identity nodeId();

  Identity runScope();

  PackageDigest packageDigest();

  ConfigView config();

  StateAccess state();

  /** 只有当前线程的 onEvent 可以登记一个意图。宿主须对输出与意图互斥做整轮校验。 */
  default AsyncAccess async() {
    throw new UnsupportedOperationException("OPERATOR_STRICT_ASYNC_UNAVAILABLE");
  }

  /** 原有登记和取消始终只操作事件时间。 */
  default TimerAccess timers() {
    throw new UnsupportedOperationException("OPERATOR_EVENT_TIME_TIMER_UNAVAILABLE");
  }

  /** 只有通过组合准入的新包可以使用。旧宿主不可将运行时钟回退为事件时间。 */
  default ManagedTime managedTime() {
    throw new UnsupportedOperationException("OPERATOR_MANAGED_TIME_UNAVAILABLE");
  }

  Map<Identity, ResourceSnapshot> resources();

  void diagnose(Diagnostic diagnostic);

  /**
   * Fails outside an active callback. A retained view must fail after callback exit or on another
   * thread.
   */
  CallbackView current();

  interface CallbackView {
    PublicValue businessKey();

    Identity keyDomain();

    Kind kind();

    /** Deterministic host observation for the round, not a direct wall-clock read. */
    PublicValue.TimestampValue processingTime();

    /** Null means no published event-time frontier; never coerced to epoch or infinity. */
    PublicValue.TimestampValue watermark();

    /** 当前定时器轮次正在结算的候选 W。已发布前沿仍以 watermark() 为准。 */
    default PublicValue.TimestampValue targetWatermark() { return null; }
  }

  enum Kind {
    UNIT_INIT,
    EVENT,
    WATERMARK,
    TIMER,
    ASYNC_RESULT,
    INPUT_END
  }
}
