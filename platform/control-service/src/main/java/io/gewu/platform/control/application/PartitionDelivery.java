package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.plan.PartitionUpdate.Output;
import io.gewu.platform.plan.ResultDelivery.*;
import java.util.*;

/** 控制面按已提交帧构建交付索引。只在分区协调器的互斥区内读写，HTTP 调用在锁外执行。 */
public final class PartitionDelivery {
  /** 宿主按冻结版本提供已准入的目标。端点指纹不含凭据，轮换密钥不改变查证地址。 */
  public interface Sink {
    Target target();
    PackageDigest endpoint();
    Reply put(Attempt attempt, byte[] payload);
    Reply query(Attempt attempt);
  }

  public enum Finding { UNKNOWN, APPLIED, REJECTED, CONFLICT }

  public record Reply(Finding finding, Receipt receipt) {
    public Reply {
      Objects.requireNonNull(finding);
      if ((finding == Finding.APPLIED) != (receipt != null)) {
        throw new IllegalArgumentException("DELIVERY_EVIDENCE_INVALID");
      }
    }
  }

  /** 明确拒绝与证据冲突均暂停，保留原责任供人工核实。普通未命中不构成拒绝。 */
  public enum Hold { NONE, REJECTED, CONFLICT }

  public record Status(Progress progress, PackageDigest endpoint, Hold hold) {}

  /** 仅预留时 reply 为空。每条记录都绑定当前许可、原尝试及实际端点，回放时重做校验。 */
  public record Change(Permit sender, Attempt attempt, PackageDigest endpoint, Reply reply) {
    public Change {
      List.of(sender, attempt, endpoint);
    }
  }

  private record Item(PartitionCommit frame, Output output, Status status) {}

  private final Map<Identity, Item> effects = new HashMap<>();
  private final Map<Target, PackageDigest> bindings = new HashMap<>();
  private final Map<Identity, Deque<Identity>> queues = new HashMap<>();
  private final Map<Identity, Identity> latest = new LinkedHashMap<>();

  void validate(Candidate candidate) {
    for (var output : candidate.update().outputs()) {
      var previous = effects.get(output.delivery().effectId());
      if (previous != null && !previous.output.equals(output)) {
        throw new IllegalArgumentException("DELIVERY_CONTENT_CONFLICT");
      }
    }
  }

  void register(Candidate candidate) {
    for (var output : candidate.update().outputs()) {
      var delivery = output.delivery();
      // 原位置重读即使跨帧出现，也只保留首次登记的进度和顺序。
      var item = new Item(candidate.frame(), output, new Status(delivery.pending(), null, Hold.NONE));
      if (effects.putIfAbsent(delivery.effectId(), item) == null) {
        latest.put(delivery.target().targetId(), delivery.effectId());
        queues.computeIfAbsent(delivery.target().targetId(), ignored -> new ArrayDeque<>())
            .addLast(delivery.effectId());
      }
    }
  }

  Status status(Identity effect) {
    var item = effects.get(effect);
    if (item == null) throw new IllegalArgumentException("DELIVERY_NOT_COMMITTED");
    return item.status;
  }

  /** 当前分区各目标尚未结清的责任总数，含回执未知和挂起项。队首展示不能代替积压计数。 */
  long outstanding() {
    return queues.values().stream().mapToLong(Deque::size).sum();
  }

  Status pending(Identity target) {
    var queue = queues.get(target);
    return queue == null || queue.isEmpty() ? null : status(queue.getFirst());
  }

  int outstanding(Identity target) {
    var queue = queues.get(target);
    return queue == null ? 0 : queue.size();
  }

  /** 每个目标只展示阻塞队首，清空后保留最近确认。新输出不能掩盖先前丢失的回执。 */
  List<Status> observed() {
    return latest.entrySet().stream().map(entry -> {
      var queue = queues.get(entry.getKey());
      return status(queue.isEmpty() ? entry.getValue() : queue.getFirst());
    }).toList();
  }

  Optional<Status> first(Target target, PackageDigest endpoint) {
    var queue = queues.get(target.targetId());
    if (queue == null || queue.isEmpty()) return Optional.empty();

    var status = status(queue.getFirst());
    // 首次预留固定整个版本的地址，后续责任也不能复用旧版本悄悄换址。
    var bound = bindings.get(target);
    if (!status.progress.delivery().target().equals(target) || (bound != null && !bound.equals(endpoint))) {
      throw new IllegalStateException("DELIVERY_BINDING_CHANGED");
    }
    return Optional.of(status);
  }

  byte[] payload(Identity effect) {
    return PartitionUpdate.decode(effects.get(effect).output.payload());
  }

  /** 写前、提交前和恢复时从同一份原帧重算，禁止直接信任日志中的状态快照。 */
  Status transition(Change change, Authority authority) {
    var attempt = change.attempt;
    var current = first(attempt.target(), change.endpoint).orElseThrow();
    var progress = current.progress;
    if (!change.sender.equals(authority.current()) || current.hold != Hold.NONE
        || !attempt.effectId().equals(progress.delivery().effectId())) {
      throw new IllegalStateException("DELIVERY_NOT_CURRENT");
    }

    var frame = effects.get(attempt.effectId()).frame;
    var proof = new Confirmation(frame.reference(), authority.head());
    if (change.reply == null) {
      var reserved = frame.reserveDelivery(authority, change.sender, proof, progress, payload(attempt.effectId()));
      if (!reserved.attempt().equals(attempt)) throw new IllegalArgumentException("DELIVERY_ATTEMPT_MISMATCH");
      return new Status(reserved, change.endpoint, Hold.NONE);
    }

    if (!progress.attempt().equals(attempt)) throw new IllegalArgumentException("DELIVERY_ATTEMPT_MISMATCH");
    return switch (change.reply.finding) {
      case APPLIED -> new Status(progress.acknowledge(change.reply.receipt), change.endpoint, Hold.NONE);
      case REJECTED -> new Status(progress, change.endpoint, Hold.REJECTED);
      case CONFLICT -> new Status(progress, change.endpoint, Hold.CONFLICT);
      case UNKNOWN -> throw new IllegalArgumentException("DELIVERY_NO_NEW_EVIDENCE");
    };
  }

  void install(Change change, Authority authority) {
    var next = transition(change, authority);
    var effect = change.attempt.effectId();
    var item = effects.get(effect);
    bindings.putIfAbsent(change.attempt.target(), change.endpoint);
    effects.put(effect, new Item(item.frame, item.output, next));
    if (next.progress.state() == State.ACKNOWLEDGED) {
      queues.get(change.attempt.target().targetId()).removeFirst();
    }
  }
}
