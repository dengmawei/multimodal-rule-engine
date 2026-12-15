package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStartException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KafkaSourceIntakeTest {
  @Test
  void fullSourceWaitsBeforeCompactingAndThenResumesIntake() {
    var time = new AtomicLong();
    var intake = new KafkaSourceIntake(true, time::get);
    var actions = new ArrayList<String>();
    assertThrows(RunStartException.class, () -> intake.poll(() -> {
      actions.add("receive");
      throw new RunStartException("TIME_INPUT_RETENTION_QUOTA", 429);
    }, () -> fail("满额时先留出执行结算的时间")));

    time.addAndGet(Duration.ofMillis(499).toNanos());
    assertTrue(intake.waiting());
    assertFalse(intake.poll(() -> fail("等待期不读 Kafka"), () -> fail("等待期不建立回收切点")));
    time.addAndGet(Duration.ofMillis(1).toNanos());
    assertFalse(intake.waiting());
    assertTrue(intake.poll(() -> fail("回收成功后的下一轮恢复拉取"), () -> {
      actions.add("compact");
      return true;
    }));
    assertFalse(intake.poll(() -> actions.add("receive"), () -> fail("同一次满额不重复回收")));
    assertEquals(List.of("receive", "compact", "receive"), actions);
  }

  @Test
  void transientCompactionWaitsAgainAndEmptyCompactionStillAllowsPolling() {
    var time = new AtomicLong(Long.MAX_VALUE);
    var intake = new KafkaSourceIntake(true, time::get);
    assertThrows(RunStartException.class, () -> intake.poll(
        () -> { throw new RunStartException("TIME_INPUT_RETENTION_QUOTA", 429); },
        () -> fail("第一次满额先等待")));

    time.addAndGet(Duration.ofMillis(500).toNanos());
    var failure = assertThrows(RunStartException.class, () -> intake.poll(() -> fail("切点未就绪时暂缓拉取"),
        () -> { throw new RunStartException("TIME_RETENTION_CHECKPOINT_PENDING", 409); }));
    assertEquals("TIME_RETENTION_CHECKPOINT_PENDING", failure.code());
    assertTrue(intake.waiting());

    time.addAndGet(Duration.ofMillis(500).toNanos());
    var actions = new ArrayList<String>();
    assertFalse(intake.poll(() -> actions.add("receive"), () -> {
      actions.add("compact");
      return false;
    }));
    assertEquals(List.of("compact", "receive"), actions);
  }

  @Test
  void onlyRetentionPressureCanDeferAutomaticCompactionAndClosingClearsIt() {
    var time = new AtomicLong();
    var intake = new KafkaSourceIntake(true, time::get);
    assertThrows(RunStartException.class, () -> intake.poll(
        () -> { throw new RunStartException("TIME_INPUT_SOURCE_KEY_QUOTA", 429); },
        () -> fail("来源键额度不允许触发位置回收")));
    assertFalse(intake.waiting());

    var disabled = new KafkaSourceIntake(false, time::get);
    assertThrows(RunStartException.class, () -> disabled.poll(
        () -> { throw new RunStartException("TIME_INPUT_RETENTION_QUOTA", 429); },
        () -> fail("未启用自动回收")));
    assertFalse(disabled.waiting());

    assertThrows(RunStartException.class, () -> intake.poll(
        () -> { throw new RunStartException("TIME_INPUT_RETENTION_QUOTA", 429); },
        () -> fail("第一次满额先等待")));
    intake.clear();
    assertFalse(intake.waiting());
    assertFalse(intake.poll(() -> {}, () -> fail("重建消费源后读原位置")));
  }
}
