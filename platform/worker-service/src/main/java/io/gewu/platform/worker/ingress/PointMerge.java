package io.gewu.platform.worker.ingress;

import io.gewu.platform.worker.ingress.PointRouter.Message;
import java.util.*;

/** 一轮只归并固定的已提交前缀。每分区最多保留一次拉取，空 poll 不能证明已到末端。 */
final class PointMerge {
  private static final Comparator<Message> ORDER = Comparator
      .comparingLong((Message row) -> row.first().timestampMillis())
      .thenComparingInt(row -> row.source().partition())
      .thenComparingLong(row -> row.source().position());

  private final Map<Integer, Long> ends;
  private final Set<Integer> exhausted = new HashSet<>();
  private final Map<Integer, Deque<Message>> buffers = new HashMap<>();
  private final PriorityQueue<Message> heads = new PriorityQueue<>(ORDER);

  PointMerge(Map<Integer, Long> ends) {
    this.ends = Map.copyOf(ends);
    ends.keySet().forEach(p -> buffers.put(p, new ArrayDeque<>()));
  }

  Map<Integer, Long> ends() { return ends; }

  boolean needsInput(int partition) {
    return !exhausted.contains(partition) && buffers.get(partition).isEmpty();
  }

  boolean finished() {
    return exhausted.size() == ends.size() && heads.isEmpty();
  }

  void append(int partition, List<Message> rows, long nextPosition) {
    if (!needsInput(partition)) throw new IllegalStateException("PARTITION_NOT_READY");
    var queue = buffers.get(partition);
    queue.addAll(rows);
    if (!queue.isEmpty()) heads.add(queue.element());
    // 事务标记和中止记录可占用位置，以 Kafka 游标为准，不能靠报文数判断。
    if (nextPosition >= ends.get(partition)) exhausted.add(partition);
  }

  List<Message> drain() {
    return drain(Integer.MAX_VALUE);
  }

  int buffered() {
    return buffers.values().stream().mapToInt(Deque::size).sum();
  }

  List<Message> drain(int limit) {
    if (ends.keySet().stream().anyMatch(this::needsInput)) return List.of();

    var ready = new ArrayList<Message>();
    while (!heads.isEmpty() && ready.size() < limit) {
      var partition = heads.remove().source().partition();
      var queue = buffers.get(partition);
      ready.add(queue.remove());
      if (!queue.isEmpty()) heads.add(queue.element());
      // 该分区的下一条可能早于其余所有队首。补齐前不能让其他分区抢跑。
      else if (needsInput(partition)) break;
    }
    return ready;
  }
}
