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
import io.gewu.platform.plan.SamplingTransfer;
import java.util.concurrent.atomic.AtomicBoolean;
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
    default Prepared prepareBatch(PartitionBatch batch, SubmitTiming timing) {
      var ref = batch.reference();
      if (timing != null) timing.referenced = System.nanoTime();
      var entry = new Entry(Entry.FORMAT, batch.writer(), ref.result(), batch);
      if (timing != null) timing.validated = System.nanoTime();
      return new Prepared(ref, prepare(entry));
    }

    /** 仅准备不可变材料，不得访问生产者、分区状态或写入日志。 */
    default Consumer<Runnable> prepare(Entry entry) {
      return recheck -> append(entry, recheck);
    }
    default void appendAll(List<Entry> entries, Runnable recheck) {
      if (entries.size() != 1) throw new UnsupportedOperationException("JOURNAL_BATCH_UNSUPPORTED");
      append(entries.get(0), recheck);
    }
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

  record Prepared(Attempt reference, Consumer<Runnable> write) {}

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
  private volatile boolean closed;
  private AtomicBoolean barrier;
  private Boundary segmentStart;
  private final Set<Boundary> cuts = new HashSet<>();

  /** 只采信本日志的有序前缀。同序不同版本必须是已登记的交接头。 */
  synchronized boolean contains(Boundary at) {
    return cuts.contains(at) || at.equals(start) || at.commitSeq() > 0 && at.commitSeq() <= head.commitSeq()
        && committed(at.commitSeq()).reference().result().equals(at);
  }

  synchronized boolean consecutive(Boundary left, Boundary right) {
    return left.equals(right) || contains(left) && contains(right)
        && SamplingTransfer.resume(left, right.partition()).equals(right);
  }

  private void writable() {
    requireLive();
    if (barrier != null && barrier.get()) throw new IllegalStateException("PARTITION_TRANSFER_PENDING");
  }

  /** 与追加和回执预留互斥。冻结后直到整组安装完成或准备取消才可追加。 */
  public synchronized SamplingTransfer.Cut cut(Permit owner, AtomicBoolean freeze) {
    requireLive();
    if (!owner.equals(current)) throw new IllegalStateException("JOURNAL_FENCED");
    if (freeze != null) {
      writable();
      barrier = freeze;
    }
    Long position = null;
    boolean stateOnly = false;
    if (head.commitSeq() > segmentStart.commitSeq()) {
      var steps = committed(head.commitSeq()).steps();
      var last = steps.get(steps.size() - 1);
      position = last.position();
      stateOnly = last.points().isEmpty() && last.downstream().isEmpty() && last.deliveries().isEmpty();
    }

    return new SamplingTransfer.Cut(current, segmentStart, head, position, stateOnly, ledger.responsibilities());
  }

  /** 控制决定已持久化后逐日志登记。即使中途失败，整组屏障也不能提前打开。 */
  public synchronized void transfer(AtomicBoolean freeze, SamplingTransfer.Cut cut, Permit next) {
    requireLive();
    if (freeze != barrier || !freeze.get()) throw new IllegalStateException("PARTITION_NOT_FROZEN");
    if (current.equals(next)) return;
    if (!current.equals(cut.owner()) || !head.equals(cut.head()))
      throw new IllegalStateException("PARTITION_HEAD_MISMATCH");
    var grant = new Entry(Entry.FORMAT, next, SamplingTransfer.resume(head, next.partition()), null);
    validate(grant);
    stopped = true;
    log.append(grant, () -> {
      access.requireWriter(next);
      if (!freeze.get()) throw new IllegalStateException("PARTITION_NOT_FROZEN");
    });
    install(grant);
    stopped = false;
  }

  PartitionJournal(Boundary start, Identity stateVersion, Permit next, Access access, Log log) {
    // 重开必须从原始版本的首个切点回放，当前版本在完整前缀中核实。
    SamplingTransfer.resume(start, next.partition());
    if (start.commitSeq() != 0) {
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

      if (!head.partition().equals(next.partition())) throw new IllegalStateException("JOURNAL_VERSION_MISMATCH");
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
      if (current == null && !head.equals(entry.head())
          || !SamplingTransfer.resume(head, entry.writer().partition()).equals(entry.head())
          || current != null && entry.writer().ownerEpoch() <= current.ownerEpoch()) {
        throw new IllegalStateException("JOURNAL_GRANT_CONFLICT");
      }
      return;
    }

    validateBatch(batch);
  }

  private void validateBatch(PartitionBatch batch) {
    if (!batch.writer().equals(current) || !head.equals(batch.predecessor())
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
      if (current == null || !head.partition().equals(entry.head().partition())) {
        segmentStart = entry.head();
        cuts.add(segmentStart);
      }
      head = entry.head();
      current = entry.writer();
      ledger.disconnect();
      if (points != null) points.handover(current);
      grants.put(current.ownerEpoch(), current);
      return;
    }

    installBatch(entry.head(), entry.batch());
  }

  /** 在线提交保留原批共享的不可变对象，完整回读副本在准备后即可释放。恢复只安装已验证的日志批。 */
  private void installBatch(Boundary result, PartitionBatch batch) {
    head = result;
    batches.put(head.commitSeq(), batch);
    subscriptions.install(batch);
    attempts.add(batch.attemptId());
    batch.steps().forEach(step -> triggers.add(step.trigger()));
    ledger.register(batch);
  }

  public Decision submit(PartitionBatch batch) {
    return submit(batch, null);
  }

  /** 交接在独立接管日志写入。事务内同时复核来源读权，不向普通输入开放点订阅专用槽。 */
  public Decision submitHandoff(PartitionBatch batch, Runnable authorize) {
    PointSubscription.rejectReserved(batch);
    return submit(batch, Objects.requireNonNull(authorize));
  }

  synchronized PointSubscription.Progress subscription(Permit owner, PointSubscription.Route route) {
    recoveryHead(owner);
    return subscriptions.find(route);
  }

  /** 订阅槽只允许由点流接管入口写入。提交前再核验读权，不在两个分区锁间交叉等待。 */
  Decision submit(PartitionBatch batch, Runnable checkRead) {
    return submit(batch, checkRead, null);
  }

  /** 仅供本机剖析。调用线程独占，成功返回后采集，不在分区锁内回调观测者或输出日志。 */
  static final class SubmitTiming {
    long referenced, validated, prepared, acquired, checked, written, installed;
  }

  Decision submit(PartitionBatch batch, Runnable checkRead, SubmitTiming timing) {
    // 仅使用调用方已持有的不可变原批做摘要和编解码，可与上一轮的交付事务并行。
    // 准备不产生事务；许可、前驱、读权和容量仍在分区锁内按实时状态逐项核验。
    var prepared = log.prepareBatch(batch, timing);
    if (timing != null) timing.prepared = System.nanoTime();
    return commit(batch, prepared, checkRead, timing);
  }

  private synchronized Decision commit(PartitionBatch batch, Prepared prepared,
                                       Runnable checkRead, SubmitTiming timing) {
    if (timing != null) timing.acquired = System.nanoTime();
    var ref = prepared.reference();
    writable();
    if (!current.equals(batch.writer())) throw new IllegalStateException("JOURNAL_FENCED");
    access.requireWriter(current);

    if (batch.equals(batches.get(ref.result().commitSeq()))) return new Decision(ref, Outcome.COMMITTED);
    if (checkRead != null) checkRead.run();
    else PointSubscription.rejectReserved(batch);
    validateBatch(batch);
    if (points != null) {
      points.prepare(batch, true);
      points.authorize(batch);
    }
    access.requireAccepted(batch);
    ledger.checkCapacity(batch);

    // 同分区只有一个事务在途。失联后封存整个会话，禁止用本地旧头推断未提交。
    if (timing != null) timing.checked = System.nanoTime();
    stopped = true;
    try {
      prepared.write().accept(() -> {
        access.requireWriter(current);
        access.requireAccepted(batch);
        if (checkRead != null) checkRead.run();
        if (points != null) points.authorize(batch);
      });
      if (timing != null) timing.written = System.nanoTime();
      installBatch(ref.result(), batch);
      if (points != null) points.install(batch);
      stopped = false;
      if (timing != null) timing.installed = System.nanoTime();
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
    return trackPoints(owner, bindings, authorization, retainedEvents, false);
  }

  /** 只有常驻点目标明确支持未生效记录，其他点流仍按原触发身份解码。 */
  public synchronized PointStream trackPoints(Permit owner, List<PointStream.Binding> bindings,
                                              PointStream.Access authorization, int retainedEvents, boolean resident) {
    var target = recoveryHead(owner);
    if (points != null) throw new IllegalStateException("POINT_STREAM_ALREADY_OPEN");
    var stream = new PointStream(this, owner, bindings, authorization, retainedEvents, resident);
    var cursor = start;
    while (cursor.commitSeq() < target.commitSeq()) {
      var batch = PartitionSnapshot.next(this, cursor);
      stream.prepare(batch, true);
      stream.install(batch);
      cursor = batch.reference().result();
    }
    if (!consecutive(cursor, recoveryHead(owner))) throw new IllegalStateException("POINT_BOUNDARY_MISMATCH");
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
    writable();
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

  void record(Permit writer, List<DeliveryLedger.Event> events, Runnable authorize) {
    if (events.isEmpty()) return;
    writable();
    deliveries(writer);
    authorize.run();
    var entries = events.stream().map(event -> new Entry(Entry.FORMAT, current, head, null, event)).toList();
    stopped = true;
    try {
      log.appendAll(entries, () -> {
        access.requireWriter(current);
        authorize.run();
      });
      entries.forEach(this::install);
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
  public Identity stateVersion() { return stateVersion; }

  /** 关闭成功才允许调度器遗忘旧许可。事务失联导致的停写仍须查证。 */
  public boolean closed() { return closed; }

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
    if (closed) return;
    stopped = true;
    log.close();
    closed = true;
  }
}
