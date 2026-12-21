package io.gewu.platform.servicehttp;

import java.util.List;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** 仅用于相互独立的只读调用。没有排队容量，线程占满时调用方同步读取，不丢弃校验。 */
public final class ParallelReads implements AutoCloseable {
  private final ThreadPoolExecutor pool = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
      new SynchronousQueue<>(), (task, executor) -> {
        if (executor.isShutdown()) throw new RejectedExecutionException();
        task.run();
      });

  /** 主线程继续读取本地责任，返回前必须等到远端校验通过。双重失败时保留原先优先校验的异常。 */
  public <T> T verified(Runnable verify, Supplier<T> read) {
    var check = CompletableFuture.runAsync(verify, pool);
    try {
      return read.get();
    } finally {
      result(check);
    }
  }

  public <T,R> List<R> map(List<T> inputs, Function<T,R> read) {
    var requests = inputs.stream().map(input -> CompletableFuture.supplyAsync(() -> read.apply(input), pool))
        .toList();
    // 等待本次所有读取结束，按输入顺序返回证明或抛出原业务异常，绝不复用上次结果。
    CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).handle((result, failure) -> null).join();
    return requests.stream().map(ParallelReads::result).toList();
  }

  private static <T> T result(CompletableFuture<T> request) {
    try {
      return request.join();
    } catch (CompletionException failure) {
      if (failure.getCause() instanceof RuntimeException known) throw known;
      throw failure;
    }
  }

  @Override public void close() {
    pool.shutdownNow();
  }
}
