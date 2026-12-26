package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.HttpDelivery.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.SamplingTransfer.Responsibility;
import io.gewu.platform.plan.PartitionUpdate.Output;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.worker.delivery.HttpTarget.Binding;
import io.gewu.platform.worker.delivery.HttpTarget.Capability;
import java.util.*;

/** 分区锁内维护的已提交责任索引。交付记录只结算原效果，不改变计算头。 */
final class DeliveryLedger {
  enum Action { RESERVE, APPLIED, NOT_APPLIED, REJECTED, CONFLICT }
  record Event(Binding binding, Attempt attempt, Action action, Identity receiptId) {
    Event {
      if (!binding.target().equals(attempt.target()) || (action == Action.APPLIED) != (receiptId != null)) {
        throw new IllegalArgumentException("DELIVERY_EVENT_INVALID");
      }
    }
  }

  static final class Item {
    final Output output;
    final Identity key;
    final Identity effect;
    final int bytes;
    Progress progress;
    Hold hold;

    Item(Output output) {
      this.output = output;
      effect = output.delivery().effectId();
      key = output.delivery().result().trigger().groupId();
      bytes = payloadBytes(output);
      progress = output.delivery().pending();
    }

    Status status() { return new Status(progress, hold); }
  }

  private static final class Queue {
    final LinkedHashMap<Identity, Deque<Item>> keys = new LinkedHashMap<>();
    Binding pinned;
    int size;
    long bytes;
    long attempts;
    long confirmed;
    int unknown;
    int held;

    void add(Item item) {
      keys.computeIfAbsent(item.key, ignored -> new ArrayDeque<>()).addLast(item);
      size++;
      bytes += item.bytes;
    }

    void acknowledge(Item item) {
      var queue = keys.get(item.key);
      queue.removeFirst();
      if (queue.isEmpty()) keys.remove(item.key);
      size--;
      bytes -= item.bytes;
      confirmed++;
    }
  }

  private final Map<Identity, Queue> queues = new HashMap<>();
  private final Map<Identity, Item> effects = new HashMap<>();
  // 交接索引只保留未结项与各代次每个目标最近一次确认，避免每次观测扫描整个计算历史。
  private record Source(long epoch, Identity target) {}
  private final Map<Identity, Source> outstanding = new LinkedHashMap<>();
  private final Map<Source, Progress> confirmed = new LinkedHashMap<>();
  private Map<Identity, Route> routes;

  List<Responsibility> responsibilities() {
    var items = new ArrayList<Responsibility>();
    confirmed.forEach((key, progress) ->
        items.add(new Responsibility(key.epoch(), progress)));
    outstanding.forEach((id, key) ->
        items.add(new Responsibility(key.epoch(), effects.get(id).progress)));
    return items;
  }

  /** Output 构造时已校验规范 Base64。直接计量原文字节，避免每轮准入都解码大正文。 */
  private static int payloadBytes(Output output) {
    var encoded = output.payload();
    int padding = encoded.endsWith("==") ? 2 : encoded.endsWith("=") ? 1 : 0;
    return encoded.length() / 4 * 3 - padding;
  }

  // 原队列、绑定和尝试保留。新代次连接时仍逐项核实原目标。
  void disconnect() { routes = null; }

  void connect(Map<Identity, Route> routes) {
    if (this.routes != null) throw new IllegalStateException("DELIVERY_ALREADY_CONNECTED");
    for (var entry : queues.entrySet()) {
      var queue = entry.getValue();
      var route = routes.get(entry.getKey());
      if (route == null || (queue.pinned != null && !queue.pinned.equals(route.target().binding()))) {
        throw new IllegalStateException("DELIVERY_BINDING_CHANGED");
      }
      for (var items : queue.keys.values()) {
        for (var item : items) requireRoute(routes, item.output);
      }
    }
    this.routes = routes;
  }

  private static Route requireRoute(Map<Identity, Route> routes, Output output) {
    var target = output.delivery().target();
    var route = routes.get(target.targetId());
    if (route == null || !route.target().binding().target().equals(target)) {
      throw new IllegalArgumentException("DELIVERY_BINDING_MISSING");
    }
    return route;
  }

  /** 新批整批准入，禁止删掉满额目标。旧记录不按新额度截断，允许在降额后继续清偿。 */
  void checkCapacity(PartitionBatch batch) {
    if (routes == null) return;
    var counts = new HashMap<Identity, Integer>();
    var bytes = new HashMap<Identity, Long>();
    for (var step : batch.steps()) {
      for (var output : step.deliveries()) {
        var route = requireRoute(routes, output);
        var id = output.delivery().target().targetId();
        var queue = queues.get(id);
        int count = counts.merge(id, 1, Integer::sum);
        long total = bytes.merge(id, (long) payloadBytes(output), Long::sum);
        if (count > route.items() || total > route.bytes()) {
          throw new IllegalArgumentException("DELIVERY_BATCH_TOO_LARGE");
        }
        if (queue != null && (count > route.items() - queue.size || total > route.bytes() - queue.bytes)) {
          throw new Full(id);
        }
      }
    }
  }

  void register(PartitionBatch batch) {
    for (var step : batch.steps()) {
      for (var output : step.deliveries()) {
        var item = new Item(output);
        if (effects.putIfAbsent(item.effect, item) != null) {
          throw new IllegalStateException("DELIVERY_DUPLICATE_EFFECT");
        }
        var target = output.delivery().target().targetId();
        outstanding.put(item.effect, new Source(batch.writer().ownerEpoch(), target));
        queues.computeIfAbsent(target, ignored -> new Queue()).add(item);
      }
    }
  }

  /** 同轮只领取不同键的队首。查证独占一轮，轮转后排在其余键之后，不能用新正文覆盖未知尝试。 */
  List<Item> next(Identity target, int limit) {
    var queue = queues.get(target);
    if (queue == null) return List.of();

    var selected = new ArrayList<Item>();
    int bytes = 0;
    for (var items : queue.keys.values()) {
      var item = items.getFirst();
      if (item.hold != null) continue;
      if (item.progress.state() != State.PENDING) {
        if (selected.isEmpty()) selected.add(item);
        break;
      }
      // 大正文仍走单笔 PUT。限制同轮解码量及后续 Base64 信封大小。
      if (!selected.isEmpty() && item.bytes > 512 * 1024 - bytes) break;
      selected.add(item);
      bytes += item.bytes;
      if (selected.size() == limit) break;
    }
    for (var item : selected) queue.keys.put(item.key, queue.keys.remove(item.key));
    return selected;
  }

  /** 只在本轮覆盖全部键且每个队首都已取得正向证明时，预览结算后的下一轮。
   * 不改变队列；确认和下一次预留按此顺序在同一事务生效。新键或缺项退回常规轮转。 */
  List<Item> followers(Identity target, List<Event> proofs) {
    var queue = queues.get(target);
    if (proofs.size() != queue.keys.size()) return List.of();
    var selected = new ArrayList<Item>(proofs.size());
    int remaining = 512 * 1024;
    var keys = queue.keys.values().iterator();
    for (var proof : proofs) {
      var items = keys.next().iterator();
      var head = items.next();
      if (proof.action() != Action.APPLIED || !head.effect.equals(proof.attempt().effectId())
          || !items.hasNext()) return List.of();
      var next = items.next();
      if (next.hold != null || next.progress.state() != State.PENDING || next.bytes > remaining)
        return List.of();
      remaining -= next.bytes;
      selected.add(next);
    }
    return selected;
  }

  void apply(Event event) {
    var attempt = event.attempt();
    var binding = event.binding();
    var item = effects.get(attempt.effectId());
    var queue = queues.get(attempt.target().targetId());
    if (item == null || queue == null || (item.hold != null && item.hold != Hold.NO_LOOKUP)
        || queue.keys.get(item.key) == null || queue.keys.get(item.key).getFirst() != item
        || (queue.pinned != null && !queue.pinned.equals(binding))
        || attempt.attemptNo() > binding.maxAttempts()) {
      throw new IllegalStateException("DELIVERY_HISTORY_CONFLICT");
    }

    if (event.action() == Action.RESERVE) {
      var delivery = item.output.delivery();
      if (item.progress.state() != State.PENDING || !delivery.target().equals(attempt.target())
          || !delivery.payloadDigest().equals(attempt.payloadDigest())
          || attempt.attemptNo() != item.progress.attemptNo() + 1) {
        throw new IllegalStateException("DELIVERY_RESERVATION_CONFLICT");
      }
      queue.pinned = binding;
      item.progress = new Progress(delivery, attempt.attemptNo(), State.UNKNOWN, null);
      queue.unknown++;
      queue.attempts++;
      if (binding.capability() == Capability.WRITE_ONLY) hold(queue, item, Hold.NO_LOOKUP);
      return;
    }

    if (!item.progress.attempt().equals(attempt)) throw new IllegalStateException("DELIVERY_ATTEMPT_MISMATCH");
    // 只写端点仍可接受本次 PUT 的直达答复，丢失后禁止另发查证。
    if (item.hold == Hold.NO_LOOKUP) {
      item.hold = null;
      queue.held--;
    }
    switch (event.action()) {
      case APPLIED -> {
        item.progress = item.progress.acknowledge(new Receipt(attempt.target(), attempt.effectId(),
            attempt.payloadDigest(), event.receiptId()));
        queue.unknown--;
        queue.acknowledge(item);
        confirmed.put(outstanding.remove(attempt.effectId()), item.progress);
      }
      case NOT_APPLIED -> {
        if (binding.capability() != Capability.FENCED_LOOKUP) {
          throw new IllegalStateException("DELIVERY_NEGATIVE_UNSUPPORTED");
        }
        item.progress = item.progress.reconcile(new Inquiry(attempt, Finding.NOT_APPLIED, null));
        queue.unknown--;
        if (attempt.attemptNo() == binding.maxAttempts()) hold(queue, item, Hold.EXHAUSTED);
      }
      case REJECTED -> hold(queue, item, Hold.REJECTED);
      case CONFLICT -> hold(queue, item, Hold.CONFLICT);
      default -> throw new IllegalStateException("DELIVERY_HISTORY_CONFLICT");
    }
  }

  private void hold(Queue queue, Item item, Hold hold) {
    item.hold = hold;
    queue.held++;
  }

  Status status(Identity effectId) {
    var item = effects.get(effectId);
    if (item == null) throw new IllegalArgumentException("DELIVERY_UNKNOWN_EFFECT");
    return item.status();
  }

  Backlog backlog(Identity target) {
    var q = queues.get(target);
    return q == null ? new Backlog(0, 0, 0, 0, 0, 0)
        : new Backlog(q.size, q.bytes, q.unknown, q.held, q.attempts, q.confirmed);
  }
}
