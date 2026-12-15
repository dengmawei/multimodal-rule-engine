package io.gewu.platform.packages.installation.application;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** Managed periodic driver; no queue, task authority or recovery material is held here. */
public final class InstallationPump implements AutoCloseable {
  private final InstallationDriver driver;
  private final long delayMillis;
  private final ScheduledExecutorService executor;
  private volatile List<InstallationDriver.Observation> latest = List.of();
  private volatile String scanStatus = "NOT_STARTED";
  private boolean started, closed;

  public InstallationPump(InstallationDriver driver, long delayMillis) {
    this.driver = Objects.requireNonNull(driver);
    if (delayMillis < 50 || delayMillis > 60000)
      throw new IllegalArgumentException("bounded scan delay required");
    this.delayMillis = delayMillis;
    executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "installation-driver");
              t.setDaemon(true);
              return t;
            });
  }

  public synchronized void start() {
    if (closed) throw new IllegalStateException("INSTALLATION_PUMP_CLOSED");
    if (started) return;
    started = true;
    executor.scheduleWithFixedDelay(
        () -> {
          try {
            latest = driver.tick();
            scanStatus = "OBSERVED";
          } catch (RuntimeException e) {
            scanStatus = "CANDIDATE_SCAN_UNAVAILABLE";
          }
        },
        0,
        delayMillis,
        TimeUnit.MILLISECONDS);
  }

  public List<InstallationDriver.Observation> latest() {
    return latest;
  }

  public String scanStatus() {
    return scanStatus;
  }

  public synchronized void close() throws IOException {
    closed = true;
    executor.shutdown();
    try {
      if (!executor.awaitTermination(5, TimeUnit.SECONDS))
        throw new IOException("INSTALLATION_PUMP_STOP_PENDING");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("INSTALLATION_PUMP_STOP_INTERRUPTED");
    }
    // Never cancel/clear durable installations merely because the management app is stopping.
  }
}
