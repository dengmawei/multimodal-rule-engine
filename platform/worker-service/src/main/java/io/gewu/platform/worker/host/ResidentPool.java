package io.gewu.platform.worker.host;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 固定槽之外的线程预算。整组先占额，任何目标都不依赖另一目标退出才能调度。 */
final class ResidentPool implements AutoCloseable {
  private final Semaphore available;
  private final ThreadPoolExecutor executor;

  ResidentPool(int size) {
    if (size < 0) throw new IllegalArgumentException("WORKER_RUNTIME_CAPACITY");
    available = new Semaphore(size);
    var numbers = new AtomicInteger();
    executor = size == 0 ? null : new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(size), task -> {
          var thread = new Thread(task, "sampling-resident-" + numbers.incrementAndGet());
          thread.setContextClassLoader(ResidentPool.class.getClassLoader());
          return thread;
        });
  }

  Group reserve(int targets) {
    int size = Math.incrementExact(targets);
    if (targets <= 0 || executor == null || executor.isShutdown() || !available.tryAcquire(size))
      throw new IllegalStateException("WORKER_RUNTIME_CAPACITY");
    return new Group(size);
  }

  final class Group implements AutoCloseable {
    private final int size;
    private int submitted;
    private boolean released;

    private Group(int size) { this.size = size; }

    synchronized Future<?> submit(Runnable task) {
      if (released || submitted == size) throw new IllegalStateException("WORKER_RUNTIME_CAPACITY");
      var future = executor.submit(task);
      submitted++;
      return future;
    }

    synchronized void retryCleanup(Runnable task) {
      if (released) throw new IllegalStateException("WORKER_RUNTIME_RELEASED");
      executor.execute(task);
    }

    @Override public synchronized void close() {
      if (!released) available.release(size);
      released = true;
    }
  }

  @Override public void close() throws InterruptedException {
    if (executor == null) return;
    executor.shutdown();
    if (!executor.awaitTermination(30, TimeUnit.SECONDS))
      throw new IllegalStateException("WORKER_RUNTIME_DRAINING");
  }
}
