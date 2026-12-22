package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PartitionDelivery.Sink;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** 单空间内按规则和目标标识串行，跨控制修订、封存段和绑定版本共用同一占位。 */
final class PointDelivery implements AutoCloseable {
  record Key(String graph, Identity target) {}
  record Work(Key key, Runnable task) {}

  private final LongSupplier clock;
  private final ThreadPoolExecutor workers;
  private final Set<Key> busy = ConcurrentHashMap.newKeySet();
  private final Map<Key, Long> unknownSince = new ConcurrentHashMap<>();
  private Key resume;

  PointDelivery(LongSupplier clock, int concurrency, int capacity) {
    if (concurrency < 1 || concurrency > 32 || capacity < 1 || capacity > 1024) {
      throw new IllegalArgumentException("POINT_DELIVERY_LIMIT_INVALID");
    }
    this.clock = clock;
    workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(capacity));
  }

  /** 单个定时器扫描日志队首。满载时下轮从未入队的键继续，不在调度线程代跑或丢弃责任。 */
  void schedule(List<Work> ready) {
    unknownSince.entrySet().removeIf(entry -> elapsed(entry.getValue()));
    int start = 0;
    for (int i = 0; i < ready.size(); i++) {
      if (ready.get(i).key().equals(resume)) {
        start = i;
        break;
      }
    }
    resume = null;
    for (int i = 0; i < ready.size(); i++) {
      var work = ready.get((start + i) % ready.size());
      var key = work.key();
      if (!busy.add(key)) continue;
      if (unknownSince.containsKey(key)) {
        busy.remove(key);
        continue;
      }

      try {
        workers.execute(() -> {
          try {
            work.task().run();
          } finally {
            busy.remove(key);
          }
        });
      } catch (RejectedExecutionException full) {
        busy.remove(key);
        resume = key;
        return;
      }
    }
  }

  private boolean elapsed(long since) {
    return clock.getAsLong() - since >= TimeUnit.SECONDS.toNanos(1);
  }

  /** 仅排入键，执行时从最早未结清的段重读。预留和原尝试身份全部归分区日志所有。 */
  void drain(Key key, List<PartitionCoordinator> partitions, Map<Target, Sink> sinks,
             int limit, Runnable verify, Runnable beforeRequest) {
    var since = unknownSince.get(key);
    if (since != null && !elapsed(since)) return;

    for (var partition : partitions) {
      while (limit > 0) {
        var head = partition.pending(key.target());
        if (head == null) break;
        if (head.hold() != PartitionDelivery.Hold.NONE) return;
        var target = head.progress().delivery().target();
        var sink = sinks.get(target);
        if (sink == null || !target.equals(sink.target())) {
          throw new RunStartException("TARGET_BINDING_UNAVAILABLE", 409);
        }

        verify.run();
        var result = partition.deliverNext(partition.owner(), sink, beforeRequest).orElseThrow();
        if (result.progress().state() != State.ACKNOWLEDGED) {
          unknownSince.put(key, clock.getAsLong());
          return;
        }
        unknownSince.remove(key);
        limit--;
      }
    }
  }

  @Override public void close() {
    workers.shutdownNow();
  }
}
