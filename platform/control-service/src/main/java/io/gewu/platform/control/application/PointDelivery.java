package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 仅由规则的串行驱动调用。调度只记查证间隔，交付权和尝试身份始终取自分区日志。 */
final class PointDelivery {
  private final LongSupplier clock;
  private final Map<Target, Long> unknownSince = new HashMap<>();

  PointDelivery(LongSupplier clock) {
    this.clock = clock;
  }

  boolean drain(List<PartitionCoordinator> partitions, Collection<Target> targets,
                Map<Target, PartitionDelivery.Sink> sinks, int limit, Runnable verify) {
    if (sinks.isEmpty()) return false;

    // 各目标轮流推进一笔。队首未知、被拒或没有新责任时，本轮只退出该目标。
    boolean advanced = false;
    var ready = new ArrayList<>(targets);
    for (int round = 0; round < limit && !ready.isEmpty(); round++) {
      for (var it = ready.iterator(); it.hasNext();) {
        var target = it.next();
        var sink = sinks.get(target);
        if (sink == null) throw new RunStartException("TARGET_BINDING_UNAVAILABLE", 409);
        if (advance(partitions, target, sink, verify)) advanced = true;
        else it.remove();
      }
    }
    return advanced;
  }

  private boolean advance(List<PartitionCoordinator> partitions, Target target,
                          PartitionDelivery.Sink sink, Runnable verify) {
    var since = unknownSince.get(target);
    if (since != null && clock.getAsLong() - since < TimeUnit.SECONDS.toNanos(1)) return false;

    // 从最早的封存段开始。每次向外发送或查证前重新授权，未知期间只能 GET 原尝试。
    for (var partition : partitions) {
      var head = partition.observe().deliveries().stream()
          .filter(item -> item.progress().delivery().target().equals(target)
              && item.progress().state() != State.ACKNOWLEDGED)
          .findFirst();
      if (head.isEmpty()) continue;
      if (head.get().hold() != PartitionDelivery.Hold.NONE) return false;

      verify.run();
      var result = partition.deliverNext(partition.owner(), sink).orElseThrow();
      if (result.progress().state() != State.ACKNOWLEDGED) {
        unknownSince.put(target, clock.getAsLong());
        return false;
      }
      unknownSince.remove(target);
      return true;
    }
    return false;
  }
}
