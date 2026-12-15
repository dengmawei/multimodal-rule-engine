package io.gewu.platform.workbench.graph.config;

import io.gewu.platform.workbench.graph.application.GraphSaveRecovery;
import java.util.Objects;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** 工作台生命周期拥有单线程恢复驱动，责任状态和操作身份仍由存储裁决。 */
public final class GraphSaveRecoveryPump implements AutoCloseable {
  private final GraphSaveRecovery recovery;
  private final long delayMillis;
  private final ScheduledExecutorService executor;
  private boolean started;

  public GraphSaveRecoveryPump(GraphSaveRecovery recovery, long delayMillis) {
    this.recovery = Objects.requireNonNull(recovery);
    if (delayMillis < 100 || delayMillis > 60_000)
      throw new IllegalArgumentException("graph recovery delay must be between 100 and 60000 ms");
    this.delayMillis = delayMillis;
    executor = Executors.newSingleThreadScheduledExecutor(task -> {
      var thread = new Thread(task,"graph-save-recovery");
      thread.setDaemon(true);
      return thread;
    });
  }

  public synchronized void start() {
    if (executor.isShutdown()) throw new IllegalStateException("graph save recovery pump already closed");
    if (started) return;
    started = true;
    executor.scheduleWithFixedDelay(() -> {
      try { recovery.runPage(); }
      catch (RuntimeException failure) {
        // 扫描故障后保留定时任务，下一轮继续同一持久查询，不记录 JDBC 或请求明文。
        LoggerFactory.getLogger(GraphSaveRecoveryPump.class).warn("GRAPH_SAVE_RECOVERY_SCAN_FAILED");
      }
    },delayMillis,delayMillis,TimeUnit.MILLISECONDS);
  }

  public void close() {
    executor.shutdownNow();
    try { executor.awaitTermination(5,TimeUnit.SECONDS); }
    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
  }
}
