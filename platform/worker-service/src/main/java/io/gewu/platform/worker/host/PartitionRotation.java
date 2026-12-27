package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.worker.host.PartitionScheduler.Quota;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** 仅调度器持锁调用。空间等权，空间内运行按权重轮转，运行内分区按就绪顺序领取。 */
final class PartitionRotation<P> {
  private final Map<Identity, Space> spaces = new HashMap<>();
  private final ArrayDeque<Space> rotation = new ArrayDeque<>();
  private final int maxBurst;

  PartitionRotation() { this(Integer.MAX_VALUE); }

  PartitionRotation(int maxBurst) { this.maxBurst = maxBurst; }

  private final class Space {
    final int limit;
    final Map<Identity, Run> runs = new HashMap<>();
    final ArrayDeque<Run> order = new ArrayDeque<>();
    int active;

    Space(int limit) { this.limit = limit; }

    Run next() {
      if (active >= limit) return null;
      for (int i = order.size(); i > 0; i--) {
        var run = order.removeFirst();
        if (run.active < run.quota.runSlots() && !run.ready.isEmpty()) {
          if (--run.remaining > 0) {
            order.addFirst(run);
          } else {
            run.remaining = run.burst();
            order.addLast(run);
          }
          return run;
        }
        order.addLast(run);
      }
      return null;
    }
  }

  final class Run {
    private final Space space;
    private final Quota quota;
    private final ArrayDeque<P> ready = new ArrayDeque<>();
    private int active;
    private int remaining;
    private int registrations;

    private Run(Space space, Quota quota) {
      this.space = space;
      this.quota = quota;
      remaining = burst();
    }

    private int burst() { return Math.min(maxBurst, quota.weight()); }
    boolean minimumWeight() { return quota.weight() == 1; }

    void enqueue(P partition) { ready.addLast(partition); }
    void remove(P partition) { ready.remove(partition); }

    void release() {
      active--;
      space.active--;
    }
  }

  Run register(Partition id, Quota quota) {
    var space = spaces.computeIfAbsent(id.spaceId(), key -> {
      var added = new Space(quota.spaceSlots());
      rotation.addLast(added);
      return added;
    });
    var run = space.runs.get(id.runScope());
    if (space.limit != quota.spaceSlots() || (run != null && !run.quota.equals(quota))) {
      throw new IllegalArgumentException("WORKER_QUOTA_CONFLICT");
    }

    var registered = space.runs.computeIfAbsent(id.runScope(), key -> {
      var added = new Run(space, quota);
      space.order.addLast(added);
      return added;
    });
    registered.registrations++;
    return registered;
  }

  /** 只释放已停稳的分区。其他运行和同运行未停分区的轮转位置不变。 */
  void unregister(Partition id) {
    var space = spaces.get(id.spaceId());
    var run = space.runs.get(id.runScope());
    if (--run.registrations > 0) return;
    space.runs.remove(id.runScope());
    space.order.remove(run);
    if (space.runs.isEmpty()) {
      spaces.remove(id.spaceId());
      rotation.remove(space);
    }
  }

  P claim() {
    for (int i = rotation.size(); i > 0; i--) {
      var space = rotation.removeFirst();
      rotation.addLast(space);
      var run = space.next();
      if (run != null) {
        space.active++;
        run.active++;
        return run.ready.removeFirst();
      }
    }
    return null;
  }
}
