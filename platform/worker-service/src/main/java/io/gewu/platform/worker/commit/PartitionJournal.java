package io.gewu.platform.worker.commit;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Outcome;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionHistory.Pause;
import io.gewu.platform.plan.PartitionHistory.Paused;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.PartitionBatch.Attempt;
import java.util.*;
import java.util.function.Consumer;

/**
 * 调度的单分区同步提交入口，由提交池调用。宿主持久保留原尝试和输入，确认后才安装候选。
 * 接管时先用新许可隔离旧事务、回放完整前缀，查清原批并恢复状态后才可继续调度。
 */
public final class PartitionJournal implements AutoCloseable {
  /** 由受信任宿主核对实时控制授权与已接管的有序输入。拒绝或不可用时抛出异常。 */
  public interface Access {
    void requireWriter(Permit permit);
    void requireAccepted(PartitionBatch batch);
  }

  interface Log extends AutoCloseable {
    void fenceAndReplay(Consumer<Entry> reader);
    void append(Entry entry, Runnable recheck);
    @Override void close();
  }

  /** 换权和交付都继承计算头。未写交付字段时保留已有日志的规范字节。 */
  record Entry(String format, Permit writer, Boundary head, PartitionBatch batch,
               @JsonInclude(JsonInclude.Include.NON_NULL) DeliveryLedger.Event delivery) {
    static final String FORMAT = "worker-partition-v1";

    Entry(String format, Permit writer, Boundary head, PartitionBatch batch) {
      this(format, writer, head, batch, null);
    }

    Entry {
      if (!FORMAT.equals(format) || !writer.partition().equals(head.partition())
          || (batch != null && delivery != null)
          || (batch != null && (!writer.equals(batch.writer()) || !head.equals(batch.reference().result())))) {
        throw new IllegalArgumentException("JOURNAL_ENTRY_INVALID");
      }
    }
  }

  public record Decision(Attempt attempt, Outcome outcome) {}

  /** 保留底层错误供运维辨认超时、失权与故障。宿主不能据此推断事务已中止。 */
  public static final class Uncertain extends IllegalStateException {
    private final Attempt attempt;

    private Uncertain(Attempt attempt, RuntimeException failure) {
      super("JOURNAL_QUERY_REQUIRED", failure);
      this.attempt = attempt;
    }

    public Attempt attempt() { return attempt; }
  }

  private final Log log;
  private final Access access;
  private final Identity stateVersion;
  private final Boundary start;
  private final Map<Long, Permit> grants = new HashMap<>();
  private final Map<Long, PartitionBatch> batches = new HashMap<>();
  private final Set<Identity> attempts = new HashSet<>();
  private final Set<Trigger> triggers = new HashSet<>();
  private final DeliveryLedger ledger = new DeliveryLedger();
  private final PointSubscription.Index subscriptions = new PointSubscription.Index();
  private volatile PointStream points;
  private Boundary head;
  private Permit current;
  private boolean stopped;

  PartitionJournal(Boundary start, Identity stateVersion, Permit next, Access access, Log log) {
    if (start.commitSeq() != 0 || !start.partition().equals(next.partition())) {
      throw new IllegalArgumentException("JOURNAL_START_INVALID");
    }
    this.start = start;
    this.head = start;
    this.stateVersion = Objects.requireNonNull(stateVersion);
    this.log = Objects.requireNonNull(log);
    this.access = Objects.requireNonNull(access);

    try {
      // 初始化固定事务身份本身会隔离现任生产者，必须先核验接管许可。
      access.requireWriter(next);
      log.fenceAndReplay(entry -> {
        var previous = entry.batch() == null ? entry.head() : entry.batch().predecessor();
        if (head.partition().equals(previous.partition()) && previous.commitSeq() > head.commitSeq()) {
          throw new Paused(new Pause(head.partition(), head.commitSeq() + 1,
              previous.commitSeq(), "PARTITION_REPLAY_GAP"));
        }
        validate(entry);
        install(entry);
      });

      var grant = new Entry(Entry.FORMAT, next, head, null);
      validate(grant);
      log.append(grant, () -> access.requireWriter(next));
      install(grant);
    } catch (RuntimeException failure) {
      try {
        log.close();
      } catch (RuntimeException closing) {
        failure.addSuppressed(closing);
      }
      throw failure;
    }
  }

  private void validate(Entry entry) {
    if (entry.delivery() != null) {
      if (!head.equals(entry.head()) || !entry.writer().equals(current)) {
        throw new IllegalStateException("JOURNAL_DELIVERY_CONFLICT");
      }
      return;
    }
    var batch = entry.batch();
    if (batch == null) {
      if (!head.equals(entry.head()) || (current != null && entry.writer().ownerEpoch() <= current.ownerEpoch())) {
        throw new IllegalStateException("JOURNAL_GRANT_CONFLICT");
      }
      return;
    }

    if (!entry.writer().equals(current) || !head.equals(batch.predecessor())
        || !stateVersion.equals(batch.stateVersion()) || attempts.contains(batch.attemptId())
        || batch.steps().stream().anyMatch(step -> triggers.contains(step.trigger()))) {
      throw new IllegalStateException("JOURNAL_HISTORY_CONFLICT");
    }
  }

  private void install(Entry entry) {
    if (entry.delivery() != null) {
      ledger.apply(entry.delivery());
      return;
    }
    if (entry.batch() == null) {
      current = entry.writer();
      grants.put(current.ownerEpoch(), current);
      return;
    }

    head = entry.head();
    batches.put(head.commitSeq(), entry.batch());
    subscriptions.install(entry.batch());
    attempts.add(entry.batch().attemptId());
    entry.batch().steps().forEach(step -> triggers.add(step.trigger()));
    ledger.register(entry.batch());
  }

  public synchronized Decision submit(PartitionBatch batch) {
    return submit(batch, null);
  }

  synchronized PointSubscription.Progress subscription(Permit owner, PointSubscription.Route route) {
    recoveryHead(owner);
    return subscriptions.find(route);
  }

  /** 订阅槽只允许由点流接管入口写入。提交前再核验读权，不在两个分区锁间交叉等待。 */
  synchronized Decision submit(PartitionBatch batch, Runnable checkRead) {
    requireLive();
    if (!current.equals(batch.writer())) throw new IllegalStateException("JOURNAL_FENCED");
    access.requireWriter(current);

    var ref = batch.reference();
    if (batch.equals(batches.get(ref.result().commitSeq()))) return new Decision(ref, Outcome.COMMITTED);
    if (checkRead != null) checkRead.run();
    else PointSubscription.rejectReserved(batch);
    var entry = new Entry(Entry.FORMAT, current, ref.result(), batch);
    validate(entry);
    if (points != null) {
      points.prepare(batch, true);
      points.authorize(batch);
    }
    access.requireAccepted(batch);
    ledger.checkCapacity(batch);

    // 同分区只有一个事务在途。失联后封存整个会话，禁止用本地旧头推断未提交。
    stopped = true;
    try {
      log.append(entry, () -> {
        access.requireWriter(current);
        access.requireAccepted(batch);
        if (checkRead != null) checkRead.run();
        if (points != null) points.authorize(batch);
      });
      install(entry);
      if (points != null) points.install(batch);
      stopped = false;
      return new Decision(ref, Outcome.COMMITTED);
    } catch (RuntimeException failure) {
      throw new Uncertain(ref, failure);
    }
  }

  /** 受信宿主在注册调度前一次性装配。接管须用原冻结绑定逐批核对，缺帧或异文不能开放读取。 */
  public synchronized PointStream trackPoints(Permit owner, List<PointStream.Binding> bindings,
                                              PointStream.Access authorization) {
    return trackPoints(owner, bindings, authorization, Integer.MAX_VALUE);
  }

  /** 每点允许补读的最近事件数。原分区日志仍完整保留供事务查证与重建。 */
  public synchronized PointStream trackPoints(Permit owner, List<PointStream.Binding> bindings,
                                              PointStream.Access authorization, int retainedEvents) {
    var target = recoveryHead(owner);
    if (points != null) throw new IllegalStateException("POINT_STREAM_ALREADY_OPEN");
    var stream = new PointStream(this, owner, bindings, authorization, retainedEvents);
    var cursor = start;
    while (cursor.commitSeq() < target.commitSeq()) {
      var batch = PartitionSnapshot.next(this, cursor);
      stream.prepare(batch, true);
      stream.install(batch);
      cursor = batch.reference().result();
    }
    if (!cursor.equals(recoveryHead(owner))) throw new IllegalStateException("POINT_BOUNDARY_MISMATCH");
    points = stream;
    return stream;
  }

  /** 在保管原尝试前固定点序号和状态槽。普通旧分区保持原编码。 */
  public PartitionBatch preparePoints(PartitionBatch batch) {
    if (points == null) return batch;
    synchronized (this) {
      requireLive();
      if (!current.equals(batch.writer()) || !head.equals(batch.predecessor()))
        throw new IllegalStateException("POINT_BOUNDARY_MISMATCH");
      return points.prepare(batch, false);
    }
  }

  public Optional<PartitionBatch.Step> duePoint(java.time.Instant now) {
    return points == null ? Optional.empty() : points.due(now);
  }

  public boolean pointTimer(Trigger trigger) {
    return points != null && PointStream.isExpiry(trigger);
  }

  public synchronized boolean currentPointTimer(Trigger trigger, PartitionBatch.PointUpdate update) {
    requireLive();
    return points.currentTimer(trigger, update);
  }

  /** 调度池在保留原尝试前检查，提交时再校验。额度不足不会产生未决事务。 */
  public synchronized void checkCapacity(PartitionBatch batch) {
    requireLive();
    if (!current.equals(batch.writer())) throw new IllegalStateException("JOURNAL_FENCED");
    ledger.checkCapacity(batch);
  }

  /** 仅当前会话的宿主在分区锁内访问，外部 HTTP 等待必须在锁外。 */
  DeliveryLedger deliveries(Permit writer) {
    requireLive();
    if (!current.equals(writer)) throw new IllegalStateException("JOURNAL_FENCED");
    access.requireWriter(current);
    return ledger;
  }

  void record(Permit writer, DeliveryLedger.Event event, Runnable authorize) {
    deliveries(writer);
    authorize.run();
    var entry = new Entry(Entry.FORMAT, current, head, null, event);
    stopped = true;
    try {
      log.append(entry, () -> {
        access.requireWriter(current);
        authorize.run();
      });
      install(entry);
      stopped = false;
    } catch (RuntimeException failure) {
      // 预留或回执的提交结果未知。旧会话不得派发，换权后以已提交前缀为准。
      throw new IllegalStateException("JOURNAL_DELIVERY_QUERY_REQUIRED", failure);
    }
  }

  /** 仅新代次持有完整恢复前缀且前驱未变时，才可证明旧尝试未提交。冲突须停写排查。 */
  public synchronized Decision lookup(Attempt original) {
    if (stopped) return new Decision(original, Outcome.UNKNOWN);
    if (!original.writer().equals(grants.get(original.writer().ownerEpoch()))) {
      throw new IllegalArgumentException("JOURNAL_UNKNOWN_WRITER");
    }

    var found = batches.get(original.result().commitSeq());
    if (found != null && found.reference().equals(original)) return new Decision(original, Outcome.COMMITTED);
    if (found != null || !head.equals(original.predecessor()) || attempts.contains(original.attemptId())) {
      stopped = true;
      throw new IllegalStateException("JOURNAL_ATTEMPT_CONFLICT");
    }

    return new Decision(original, current.ownerEpoch() > original.writer().ownerEpoch()
        ? Outcome.NOT_COMMITTED : Outcome.UNKNOWN);
  }

  public synchronized Boundary head() {
    requireLive();
    return head;
  }

  /** 恢复与发布镜像时重查实时许可。零号边界和编码均取自已核验的日志会话。 */
  public synchronized Boundary recoveryHead(Permit owner) {
    requireLive();
    if (!current.equals(owner)) throw new IllegalStateException("JOURNAL_FENCED");
    access.requireWriter(current);
    return head;
  }

  public Boundary start() { return start; }
  Identity stateVersion() { return stateVersion; }

  public synchronized PartitionBatch committed(long sequence) {
    requireLive();
    var batch = batches.get(sequence);
    if (batch == null) throw new IllegalStateException("JOURNAL_BATCH_MISSING");
    return batch;
  }

  private void requireLive() {
    if (stopped) throw new IllegalStateException("JOURNAL_SESSION_STOPPED");
  }

  @Override public synchronized void close() {
    stopped = true;
    log.close();
  }
}
