package io.gewu.platform.worker.commit;

import static io.gewu.platform.json.RuntimeIdentities.*;
import static io.gewu.platform.worker.commit.DeliveryJournal.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import java.util.*;

/** 交付日志独占的可重建索引。按绑定保留原顺序和未结队列，跨键确认只移除对应空洞。 */
final class DeliveryIndex {
  private static final class Entry {
    final Responsibility responsibility;
    final Boundary predecessor;
    final List<Attempt> attempts = new ArrayList<>();

    Entry(Responsibility responsibility, Boundary predecessor) {
      this.responsibility = responsibility;
      this.predecessor = predecessor;
    }

    Item snapshot() { return new Item(responsibility, List.copyOf(attempts)); }

    Attempt last() {
      if (attempts.isEmpty()) throw new IllegalStateException("DELIVERY_NOT_RESERVED");
      return attempts.get(attempts.size() - 1);
    }
  }

  private static final class Lane {
    final List<Entry> history = new ArrayList<>();
    final LinkedHashMap<Identity, Entry> open = new LinkedHashMap<>();
    final Map<BusinessKey, Deque<Entry>> keys = new HashMap<>();
    int inFlight;

    void register(Entry entry) {
      history.add(entry);
      open.put(entry.responsibility.effectId(), entry);
      keys.computeIfAbsent(entry.responsibility.key(), ignored -> new ArrayDeque<>()).addLast(entry);
    }

    Entry first() { return open.isEmpty() ? null : open.values().iterator().next(); }

    void confirm(Entry entry) {
      open.remove(entry.responsibility.effectId());
      var key = entry.responsibility.key();
      var queue = keys.get(key);
      queue.removeFirst();
      if (queue.isEmpty()) keys.remove(key);
    }
  }

  private final Map<Binding, Lane> lanes = new LinkedHashMap<>();
  private final Map<Identity, Entry> effects = new HashMap<>();

  /** 先校验整份责任，再一次安装。重复效果保留最早位置和原尝试，原绑定或载荷冲突则拒绝整批。 */
  List<Responsibility> additions(RuntimeCommit frame, Boundary committed) {
    var additions = new ArrayList<Responsibility>();
    var partition = committed.partition();
    int ordinal = 0;
    for (var calculation : frame.calculations()) {
      for (var result : calculation.results()) {
        var output = outputId(partition, calculation.key(), result);
        for (var target : result.targets()) {
          var binding = new Binding(partition, result.nodeId(), result.portId(),
              target.targetId(), target.bindingVersion());
          var effect = effectId(output, target);
          var position = new Position(committed, ordinal++);
          var item = new Responsibility(position, binding, calculation.key(), output, target, effect);
          var previous = effects.get(effect);
          if (previous == null) {
            additions.add(item);
          } else if (!previous.responsibility.target().equals(target)) {
            throw new IllegalStateException("DELIVERY_CONTENT_CONFLICT");
          }
        }
      }
    }

    return List.copyOf(additions);
  }

  Runnable prepare(RuntimeCommit frame, Boundary committed) {
    var additions = additions(frame, committed);
    return () -> {
      for (var item : additions) {
        var entry = new Entry(item, frame.predecessor());
        effects.put(entry.responsibility.effectId(), entry);
        lanes.computeIfAbsent(entry.responsibility.binding(), ignored -> new Lane()).register(entry);
      }
    };
  }

  Set<Binding> bindings() { return Set.copyOf(lanes.keySet()); }

  Progress progress(Boundary scanned, Boundary unresolved, Binding binding) {
    var lane = lane(binding);
    var first = lane.first();
    return new Progress(scanned, unresolved, first == null ? scanned : first.predecessor,
        first == null ? null : first.responsibility.position(), lane.open.size() - lane.inFlight,
        lane.inFlight, lane.history.size() - lane.open.size());
  }

  Boundary releaseThrough(Boundary scanned) {
    var release = scanned;
    for (var lane : lanes.values()) {
      var first = lane.first();
      if (first != null && first.predecessor.commitSeq() < release.commitSeq())
        release = first.predecessor;
    }
    return release;
  }

  Item item(Identity effect) { return entry(effect).snapshot(); }

  List<Item> items(Binding binding, int offset, int limit) {
    var history = lane(binding).history;
    if (offset < 0 || offset > history.size() || limit < 1)
      throw new IllegalArgumentException("DELIVERY_PAGE_INVALID");

    int end = offset + Math.min(limit, history.size() - offset);
    return history.subList(offset, end).stream().map(Entry::snapshot).toList();
  }

  private Lane lane(Binding binding) {
    var lane = lanes.get(binding);
    if (lane == null) throw new IllegalArgumentException("DELIVERY_UNKNOWN_BINDING");
    return lane;
  }

  private Entry entry(Identity effect) {
    var entry = effects.get(effect);
    if (entry == null) throw new IllegalArgumentException("DELIVERY_UNKNOWN_EFFECT");
    return entry;
  }

  /** 原尝试未知或已有确认均不得重新领取。排除证明只允许原键队首增加一次尝试号。 */
  RuntimeDelivery next(Identity effect) {
    var entry = entry(effect);
    var item = entry.responsibility;
    var queue = lane(item.binding()).keys.get(item.key());
    if (queue == null || queue.getFirst() != entry) throw new IllegalStateException("DELIVERY_NOT_KEY_HEAD");
    if (!entry.attempts.isEmpty() && entry.last().exclusionProof() == null)
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");

    long number = entry.attempts.size() + 1L;
    return new RuntimeDelivery(RuntimeMessage.VERSION, item.position().committed(), item.outputId(),
        item.target(), effect, number, attemptId(effect, number), null);
  }

  boolean changes(RuntimeDelivery evidence) {
    var last = entry(evidence.effectId()).last();
    if (last.exclusionProof() != null) throw new IllegalStateException("DELIVERY_ALREADY_EXCLUDED");
    return !last.delivery().reconcile(evidence).equals(last.delivery());
  }

  /** 重放沿用实时校验。只有已登记的原尝试及其原绑定才能改变未结队列。 */
  Runnable prepare(Kind kind, RuntimeDelivery delivery, Identity proof) {
    var entry = entry(delivery.effectId());
    var lane = lane(entry.responsibility.binding());
    if (kind == Kind.RESERVE) {
      if (!next(delivery.effectId()).equals(delivery))
        throw new IllegalStateException("DELIVERY_RESERVATION_CONFLICT");

      return () -> {
        entry.attempts.add(new Attempt(delivery, null));
        lane.inFlight++;
      };
    }

    if (kind == Kind.CONFIRM) {
      if (!changes(delivery)) throw new IllegalStateException("DELIVERY_CONFIRMATION_REQUIRED");
    } else if (kind != Kind.EXCLUDE || delivery.confirmation() != null
        || !entry.last().equals(new Attempt(delivery, null))) {
      throw new IllegalStateException("DELIVERY_EXCLUSION_CONFLICT");
    }

    return () -> {
      entry.attempts.set(entry.attempts.size() - 1, new Attempt(delivery, proof));
      lane.inFlight--;
      if (kind == Kind.CONFIRM) lane.confirm(entry);
    };
  }
}
