package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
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

  public record Entry(Grant grant, Candidate candidate) {
    public Entry {
      if ((grant == null) == (candidate == null)) throw new IllegalArgumentException("PARTITION_ENTRY_INVALID");
    }
  }

  private final Journal journal;
  private final Access access;
  private final Map<Long, Grant> grants = new HashMap<>();
  private final Map<Long, Candidate> frames = new HashMap<>();
  private Boundary head;
  private Grant owner;
  private boolean stopped;

  public PartitionCoordinator(Boundary start, Access access, Journal journal) {
    if (start.commitSeq() != 0) throw new IllegalArgumentException("PARTITION_START_REQUIRED");
    this.access = Objects.requireNonNull(access);
    this.journal = Objects.requireNonNull(journal);
    head = start;
    try {
      journal.recover(entry -> {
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

  private long epoch() {
    return owner == null ? 0 : owner.permit().ownerEpoch();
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
    } else {
      entry.candidate().frame().requireAppend(new Authority(head, owner == null ? null : owner.permit()));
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
    } else {
      var frame = entry.candidate().frame();
      frames.put(frame.commitSeq(), entry.candidate());
      head = frame.reference();
    }
  }

  @Override public synchronized void close() {
    stopped = true;
    journal.close();
  }
}
