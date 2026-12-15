package io.gewu.platform.workbench.preview.config;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** Scheduling is disposable; only durable session rows authorize and drive cleanup. */
public final class PreviewReconcilePump implements AutoCloseable {
  private final Runnable tick;
  private final long delayMillis;
  private final ScheduledExecutorService executor;
  private boolean started,closed;
  public PreviewReconcilePump(Runnable tick,Duration delay) {
    this.tick=Objects.requireNonNull(tick); delayMillis=delay.toMillis();
    if(delayMillis<100 || delayMillis>60000) throw new IllegalArgumentException("bounded reconciliation delay required");
    executor=Executors.newSingleThreadScheduledExecutor(task->{ var thread=new Thread(task,"preview-session-reconcile"); thread.setDaemon(true); return thread; });
  }
  public synchronized void start() {
    if(closed) throw new IllegalStateException("preview pump already closed");
    if(started) return;
    started=true;
    executor.scheduleWithFixedDelay(()->{
      try { tick.run(); }
      catch(RuntimeException failure) {
        LoggerFactory.getLogger(PreviewReconcilePump.class).warn("PREVIEW_RECONCILE_TICK_UNKNOWN; durable sessions retained");
      }
    },delayMillis,delayMillis,TimeUnit.MILLISECONDS);
  }
  public synchronized void close() {
    if(closed) return; closed=true; executor.shutdownNow();
    try { executor.awaitTermination(5,TimeUnit.SECONDS); }
    catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
  }
}
