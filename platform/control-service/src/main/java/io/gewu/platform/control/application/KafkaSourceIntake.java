package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStartException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** 满额后的入箱调度提示。Kafka 检查点和来源回收条件由原事务路径掌握。 */
final class KafkaSourceIntake {
  private static final long RETRY_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
  private static final String SOURCE_FULL = "TIME_INPUT_RETENTION_QUOTA";
  private static final Set<String> RETRY_COMPACTION = Set.of("TIME_RETENTION_CHECKPOINT_PENDING",
      "TIME_POSITION_COMPLETIONS_PENDING", "TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");
  private final boolean automaticCompaction;
  private final LongSupplier clock;
  private Long retryAt;

  KafkaSourceIntake(boolean automaticCompaction, LongSupplier clock) {
    this.automaticCompaction = automaticCompaction;
    this.clock = clock;
  }

  boolean waiting() {
    return retryAt != null && clock.getAsLong() - retryAt < 0;
  }

  boolean poll(Runnable receive, BooleanSupplier compact) {
    if (waiting()) return false;
    if (retryAt != null) {
      clear();
      try {
        // 等待期间执行线程可结算更多位置。先核对回收，再决定是否重读满额的 Kafka 批次。
        if (compact.getAsBoolean()) return true;
      } catch (RunStartException failure) {
        if (RETRY_COMPACTION.contains(failure.code())) defer();
        throw failure;
      }
    }

    try {
      receive.run();
      return false;
    } catch (RunStartException failure) {
      // Kafka 适配器已查回持久接管位点。来源键额度和非保管类错误沿用原诊断。
      if (automaticCompaction && SOURCE_FULL.equals(failure.code())) defer();
      throw failure;
    }
  }

  void clear() {
    retryAt = null;
  }

  private void defer() {
    retryAt = clock.getAsLong() + RETRY_DELAY_NANOS;
  }
}
