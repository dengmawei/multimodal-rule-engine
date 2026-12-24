package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.ResultDelivery.State;
import java.util.*;
import java.util.function.Consumer;

/** 每个逻辑分区由控制面独占一个日志。内存索引只从已提交前缀构建，写入失联即废弃整个会话。 */
public final class PartitionCoordinator implements AutoCloseable {
  public interface Journal extends AutoCloseable {
    void recover(Consumer<Entry> reader);
    void append(Entry entry, Runnable beforeCommit);
    @Override void close();
  }

  /** 宿主从已验证的 Worker 会话和接管记录取得授权与输入，不信任候选自报的上下文。 */
  public interface Access {
    boolean canRead(Identity worker, Partition partition);
    boolean canWrite(Identity worker, Permit permit);
    Input accepted(Boundary predecessor);
  }

  public record Grant(Identity worker, Permit permit, Boundary inherited) {
    public Grant {
      List.of(worker, permit, inherited);
      if (!permit.partition().equals(inherited.partition())) throw new IllegalArgumentException("PARTITION_MISMATCH");
    }
  }

  public record Entry(Grant grant, Candidate candidate, Change delivery) {
    public Entry(Grant grant, Candidate candidate) {
      this(grant, candidate, null);
    }

    public Entry {
      if ((grant == null ? 0 : 1) + (candidate == null ? 0 : 1) + (delivery == null ? 0 : 1) != 1) {
        throw new IllegalArgumentException("PARTITION_ENTRY_INVALID");
      }
    }
  }

  private final Journal journal;
  private final Access access;
  private final Boundary start;
  private final Map<Long, Grant> grants = new HashMap<>();
  private final Map<Long, Candidate> frames = new HashMap<>();
  private final PartitionDelivery deliveries = new PartitionDelivery();
  private final Set<Identity> inFlight = new HashSet<>();
  private final long baseEpoch;
  private Boundary head;
  private Grant owner;
  private boolean stopped;

  public PartitionCoordinator(Boundary start, Access access, Journal journal) {
    this(start, access, journal, 0);
  }

  /** 新版本的帧序号从零开始，写权代次则接续上一个已封存分区，不能回到第一代。 */
  PartitionCoordinator(Boundary start, Access access, Journal journal, long baseEpoch) {
    if (baseEpoch < 0) throw new IllegalArgumentException("PARTITION_EPOCH_INVALID");
    this.baseEpoch = baseEpoch;
    if (start.commitSeq() != 0) throw new IllegalArgumentException("PARTITION_START_REQUIRED");
    this.access = Objects.requireNonNull(access);
    this.journal = Objects.requireNonNull(journal);
    this.start = start;
    head = start;
    try {
      journal.recover(entry -> {
        // 只有日志重开时，后继引用才是缺帧证据。拒绝普通跳号提交不能冒充日志损坏。
        if (entry.grant() != null) checkPrefix(entry.grant().inherited());
        if (entry.candidate() != null) checkPrefix(entry.candidate().frame().predecessor());
        validate(entry);
        install(entry);
      });
    } catch (RuntimeException failure) {
      journal.close();
      throw failure;
    }
  }

  /** 仅控制面调度器可用。预期代次和继承头同时匹配才允许换主，迟到的调度不能复活原授权。 */
  public synchronized Grant assign(long expectedEpoch, Boundary inherited, Identity worker) {
    requireLive();
    if (expectedEpoch != epoch() || !head.equals(inherited)) {
      throw new IllegalStateException("PARTITION_ASSIGNMENT_CHANGED");
    }

    var permit = new Permit(head.partition(), Math.incrementExact(expectedEpoch),
        new Identity("permit-" + UUID.randomUUID()));
    var next = new Grant(worker, permit, head);
    persist(new Entry(next, null), () -> requireAccess(next));
    return next;
  }

  /** 探活期间不持有分区锁。换主和复用原许可都必须复核探活前的持有者与前沿。 */
  record Placement(long epoch, Boundary head, Grant owner) {}

  synchronized Placement placement() {
    requireLive();
    return new Placement(epoch(), head, owner);
  }

  synchronized Grant retain(Placement expected) {
    if (!placement().equals(expected)) throw new IllegalStateException("PARTITION_ASSIGNMENT_CHANGED");
    requireAccess(owner);
    return owner;
  }

  public synchronized Grant owner() {
    requireLive();
    return owner;
  }

  public synchronized Boundary head() {
    requireLive();
    return head;
  }

  /** worker 由认证层提供。先检查当前许可再查重，避免旧持有者通过历史成功回执绕过隔离。 */
  public synchronized Lookup submit(Identity worker, Candidate candidate) {
    requireLive();
    var frame = candidate.frame();
    requireHolder(worker, frame.writer());

    var previous = frames.get(frame.commitSeq());
    if (candidate.equals(previous)) return new Lookup(frame.reference(), Outcome.COMMITTED);

    persist(new Entry(null, candidate), () -> {
      requireHolder(worker, frame.writer());
      if (!frame.input().equals(access.accepted(head))) throw new IllegalStateException("PARTITION_INPUT_UNCONFIRMED");
    });
    return new Lookup(frame.reference(), Outcome.COMMITTED);
  }

  /** 查证必须绑定原持有者及完整帧。未找到且原许可仍可能迟到时，不能给出否定证明。 */
  public synchronized Lookup lookup(Identity worker, PartitionCommit original) {
    var permit = original.writer();
    var grant = grants.get(permit.ownerEpoch());
    if (grant == null || !grant.worker().equals(worker) || !grant.permit().equals(permit)
        || !access.canRead(worker, head.partition())) throw new SecurityException("PARTITION_LOOKUP_DENIED");

    var requested = original.reference();
    if (stopped) return new Lookup(requested, Outcome.UNKNOWN);
    var found = frames.get(original.commitSeq());
    if (found != null && found.frame().reference().equals(requested)) {
      return new Lookup(requested, Outcome.COMMITTED);
    }

    boolean excluded = epoch() > permit.ownerEpoch() || found != null;
    return new Lookup(requested, excluded ? Outcome.NOT_COMMITTED : Outcome.UNKNOWN);
  }

  /** 仅供控制面的恢复和交付读取。未完成整段回放的实例不会对外可用。 */
  public synchronized Candidate committed(long sequence) {
    requireLive();
    var candidate = frames.get(sequence);
    if (candidate == null) throw new IllegalStateException("PARTITION_FRAME_MISSING");
    return candidate;
  }

  /** 仅供控制面读取本日志已确认的进度。日志写入失联后必须重开查证。 */
  public synchronized Status delivery(Identity effect) {
    requireLive();
    return deliveries.status(effect);
  }

  synchronized Status pending(Identity target) {
    requireLive();
    return deliveries.pending(target);
  }

  synchronized int outstanding(Identity target) {
    requireLive();
    return deliveries.outstanding(target);
  }

  record Observation(Boundary start, Boundary head, Permit permit, List<Status> deliveries, long outstanding) {}

  /** 在同一分区锁下取得不可变的头、许可和交付进度。只读方不取得写权或负载。 */
  synchronized Observation observe() {
    requireLive();
    if (owner == null) throw new IllegalStateException("PARTITION_OWNER_REQUIRED");
    return new Observation(start, head, owner.permit(), deliveries.observed(), deliveries.outstanding());
  }

  synchronized void verifyFailure(Identity worker, Permit permit, Boundary before, Input input) {
    requireLive();
    requireHolder(worker, permit);
    if (!head.equals(before) || !input.equals(access.accepted(head))) {
      throw new IllegalStateException("PARTITION_INPUT_UNCONFIRMED");
    }
  }

  /** 每次仅处理指定目标的队首。预留提交成功的调用者独占一次 PUT，恢复和后续轮询只有 GET 权限。 */
  public Optional<Status> deliverNext(Grant sender, Sink sink) {
    return deliverNext(sender, sink, () -> {});
  }

  Optional<Status> deliverNext(Grant sender, Sink sink, Runnable beforeRequest) {
    var target = sink.target();
    var endpoint = sink.endpoint();
    Attempt attempt;
    byte[] payload;
    synchronized (this) {
      requireLive();
      requireHolder(sender.worker(), sender.permit());

      var first = deliveries.first(target, endpoint);
      if (first.isEmpty() || first.get().hold() != Hold.NONE) return first;
      var progress = first.get().progress();
      var delivery = progress.delivery();
      if (inFlight.contains(delivery.effectId())) return first;

      if (progress.state() == State.PENDING) {
        attempt = new Attempt(target, delivery.effectId(), delivery.payloadDigest(),
            Math.incrementExact(progress.attemptNo()));
        recordDelivery(sender, new Change(sender.permit(), attempt, endpoint, null));
        payload = deliveries.payload(attempt.effectId());
      } else {
        attempt = progress.attempt();
        payload = null;
      }
      inFlight.add(attempt.effectId());
    }

    try {
      // 预留后可能已暂停或换版。出网前复核控制修订，失败时保留原尝试，恢复只能查证。
      beforeRequest.run();
      var reply = payload == null ? sink.query(attempt) : sink.put(attempt, payload);
      synchronized (this) {
        // 网络等待期间可能已经换主。迟到答复不能代替新持有者写入。
        requireLive();
        requireHolder(sender.worker(), sender.permit());
        if (reply.finding() != Finding.UNKNOWN) {
          recordDelivery(sender, new Change(sender.permit(), attempt, endpoint, reply));
        }
        return Optional.of(deliveries.status(attempt.effectId()));
      }
    } finally {
      synchronized (this) {
        inFlight.remove(attempt.effectId());
      }
    }
  }

  private void recordDelivery(Grant sender, Change change) {
    persist(new Entry(null, null, change), () -> requireHolder(sender.worker(), sender.permit()));
  }

  private Authority authority() {
    return new Authority(head, owner == null ? null : owner.permit());
  }

  private void checkPrefix(Boundary before) {
    if (before.partition().equals(head.partition()) && before.commitSeq() > head.commitSeq()) {
      throw new PartitionHistory.Paused(new PartitionHistory.Pause(
          head.partition(), head.commitSeq() + 1, before.commitSeq(), "PARTITION_REPLAY_GAP"));
    }
  }

  private long epoch() {
    return owner == null ? baseEpoch : owner.permit().ownerEpoch();
  }

  /** 跨代次读取已提交增量。每次取证和最终放行都在同一分区锁下重查许可及冻结头。 */
  public synchronized PartitionHistory history(Identity worker, Permit permit) {
    requireLive();
    requireHolder(worker, permit);
    var frozen = head;
    return new PartitionHistory() {
      public Boundary head() { return frozen; }

      private void check() {
        requireLive();
        requireHolder(worker, permit);
        if (!frozen.equals(head)) throw new IllegalStateException("PARTITION_HEAD_CHANGED");
      }

      public Candidate committed(long sequence) {
        synchronized (PartitionCoordinator.this) {
          check();
          return PartitionCoordinator.this.committed(sequence);
        }
      }

      public Confirmation confirm(Boundary at) {
        synchronized (PartitionCoordinator.this) {
          check();
          var actual = at.commitSeq() == 0 ? start : committed(at.commitSeq()).frame().reference();
          if (!actual.equals(at)) throw new IllegalStateException("PARTITION_PREFIX_MISMATCH");
          return new Confirmation(actual, frozen);
        }
      }

      public Authority resume(Boundary applied) {
        synchronized (PartitionCoordinator.this) {
          check();
          if (!frozen.equals(applied)) throw new IllegalStateException("PARTITION_RESUME_DENIED");
          return new Authority(frozen, permit);
        }
      }
    };
  }

  private void requireLive() {
    if (stopped) throw new IllegalStateException("PARTITION_QUERY_REQUIRED");
  }

  private void requireAccess(Grant grant) {
    if (!access.canRead(grant.worker(), head.partition()) || !access.canWrite(grant.worker(), grant.permit())) {
      throw new SecurityException("PARTITION_ACCESS_DENIED");
    }
  }

  private void requireHolder(Identity worker, Permit permit) {
    if (owner == null || !owner.worker().equals(worker) || !owner.permit().equals(permit)) {
      throw new IllegalStateException("PARTITION_FENCED");
    }
    requireAccess(owner);
  }

  private void validate(Entry entry) {
    if (entry.grant() != null) {
      var grant = entry.grant();
      if (!grant.inherited().equals(head) || grant.permit().ownerEpoch() != Math.incrementExact(epoch())) {
        throw new IllegalStateException("PARTITION_GRANT_GAP");
      }
    } else if (entry.delivery() != null) {
      deliveries.transition(entry.delivery(), authority());
    } else {
      entry.candidate().frame().requireAppend(authority());
      deliveries.validate(entry.candidate());
    }
  }

  private void persist(Entry entry, Runnable authorize) {
    validate(entry);
    authorize.run();

    // 互斥区内保持原头和许可，发出记录后、提交事务前再查一次实时授权和接管材料。
    stopped = true;
    journal.append(entry, () -> {
      validate(entry);
      authorize.run();
    });
    install(entry);
    stopped = false;
  }

  private void install(Entry entry) {
    if (entry.grant() != null) {
      owner = entry.grant();
      grants.put(epoch(), owner);
    } else if (entry.delivery() != null) {
      deliveries.install(entry.delivery(), authority());
    } else {
      var frame = entry.candidate().frame();
      frames.put(frame.commitSeq(), entry.candidate());
      deliveries.register(entry.candidate());
      head = frame.reference();
    }
  }

  @Override public synchronized void close() {
    stopped = true;
    journal.close();
  }
}
