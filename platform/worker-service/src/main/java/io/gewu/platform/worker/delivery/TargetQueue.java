package io.gewu.platform.worker.delivery;

import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.*;

import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeDelivery;
import java.util.*;
import java.util.function.Function;

/** 会话锁内的单绑定调度索引。仅持有未结责任引用，不预取积压正文。 */
final class TargetQueue {
  record Slot(Responsibility item, Usage cost, RuntimeDelivery original) {}

  final Route route;
  int scanned;
  Usage backlog = Usage.ZERO;
  private Usage inFlight = Usage.ZERO;
  // 按本会话实际入队计时。领取、转未知和查证不重置未结责任的年龄。
  private final Map<Position, Long> queued = new LinkedHashMap<>();
  private long confirmed;
  private int active;
  private boolean lookingUp;
  private final Map<BusinessKey, Deque<Slot>> followers = new HashMap<>();
  private final Deque<Slot> ready = new ArrayDeque<>();
  private final Deque<Slot> unknown = new ArrayDeque<>();

  TargetQueue(Route route) { this.route = route; }

  Position oldest() { return queued.isEmpty() ? null : queued.keySet().iterator().next(); }

  long oldestMillis() {
    return queued.isEmpty() ? 0 : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
        System.nanoTime() - queued.values().iterator().next());
  }

  Status status() { return new Status(backlog, inFlight, active, unknown.size(), confirmed); }

  Usage register(Item item, Function<Target, Usage> measure) {
    scanned++;
    var attempts = item.attempts();
    var last = attempts.isEmpty() ? null : attempts.get(attempts.size() - 1);
    if (last != null && last.delivery().confirmation() != null) {
      confirmed++;
      return Usage.ZERO;
    }

    var original = last == null || last.exclusionProof() != null ? null : last.delivery();
    var responsibility = item.responsibility();
    var cost = measure.apply(responsibility.target());
    var slot = new Slot(responsibility, cost, original);
    queued.put(responsibility.position(), System.nanoTime());
    backlog = backlog.plus(cost);

    var queue = followers.putIfAbsent(responsibility.key(), new ArrayDeque<>());
    if (queue != null) {
      queue.addLast(slot);
    } else if (original != null) {
      unknown.addLast(slot);
      inFlight = inFlight.plus(cost);
    } else {
      ready.addLast(slot);
    }
    return cost;
  }

  Slot take(Operation operation, long remainingBytes) {
    Slot slot;
    if (operation == Operation.LOOKUP) {
      if (lookingUp || unknown.isEmpty()) return null;
      slot = unknown.removeFirst();
      lookingUp = true;
    } else {
      if (ready.isEmpty() || ready.getFirst().cost.bytes() > remainingBytes
          || !route.inFlight().accepts(inFlight, ready.getFirst().cost)) return null;
      slot = ready.removeFirst();
      inFlight = inFlight.plus(slot.cost);
    }
    active++;
    return slot;
  }

  void finish(Slot slot, RuntimeDelivery attempt, boolean acknowledged) {
    active--;
    if (slot.original != null) lookingUp = false;

    // 登记后任意中断均只能查原尝试。登记前读取失败可以重新领取，不能释放持久责任。
    if (!acknowledged && attempt != null) {
      unknown.addLast(new Slot(slot.item, slot.cost, attempt));
      return;
    }
    inFlight = inFlight.minus(slot.cost);
    if (!acknowledged) {
      ready.addLast(slot);
      return;
    }

    confirmed++;
    queued.remove(slot.item.position());
    backlog = backlog.minus(slot.cost);
    var key = slot.item.key();
    var queue = followers.get(key);
    if (queue.isEmpty()) followers.remove(key);
    else ready.addLast(queue.removeFirst());
  }
}
