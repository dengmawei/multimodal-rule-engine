package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SamplingEvent;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.SamplingCommit;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.HttpDelivery;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.commit.PartitionJournal.Decision;
import io.gewu.platform.worker.commit.PartitionProjection;
import io.gewu.platform.worker.commit.PartitionSnapshot;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 同一资源域共享一对执行池。宿主负责冻结路由、恢复状态、持久接管输入以及管理日志会话。
 * 每份许可仅注册一次，换权须隔离旧会话并在恢复后重新装配。S 必须是不可变分区快照。
 * 锁内仅调度、交换快照引用和记账，绝不调用算子、持久化或等待网络。
 */
public final class PartitionScheduler<S> implements AutoCloseable {
  public record Capacity(int items, long bytes) {
    public Capacity {
      if (items < 1 || bytes < 1) throw new IllegalArgumentException("WORKER_CAPACITY_INVALID");
    }

    boolean full(int count, long used, int next) {
      return count >= items || next > bytes - used;
    }
  }

  /** 在计算前预留提交容量。输入额度按规范编码计量，提交材料另受日志编码上限约束。 */
  public record Limits(int computeThreads, int ioThreads, int ioQueue, int partitions,
                       Capacity worker, Capacity partition, Capacity batch,
                       Duration quantum, boolean sequentialKeys) {
    public Limits {
      List.of(worker, partition, batch);
      if (computeThreads < 1 || ioThreads < 1 || ioQueue < 0 || partitions < 1
          || ioQueue > Integer.MAX_VALUE - ioThreads || quantum.toNanos() <= 0) {
        throw new IllegalArgumentException("WORKER_LIMIT_INVALID");
      }
    }
  }

  public record Quota(int spaceSlots, int runSlots, int weight) {
    public Quota {
      if (spaceSlots < 1 || runSlots < 1 || weight < 1) throw new IllegalArgumentException("WORKER_QUOTA_INVALID");
    }
  }

  /** 由冻结的阶段分区函数给出唯一归属，线程数和运行时代次不参与映射。 */
  @FunctionalInterface
  public interface Routing {
    Identity partition(Identity space, Identity run, Identity version, Identity stage, Identity key);
  }

  public record Event(long position, Kind kind, Trigger trigger, String source) {
    public Event {
      List.of(kind, trigger);
      if (position < 0 || (kind == Kind.INPUT && position == Long.MAX_VALUE)) {
        throw new IllegalArgumentException("WORKER_POSITION_INVALID");
      }
      PartitionUpdate.decode(source);
    }

    public static Event sampling(long position, SamplingEvent sample) {
      var input = SamplingCommit.input(sample, position, Math.incrementExact(position));
      var bytes = new SamplingEventJsonCodec().writeEvent(sample).getBytes(UTF_8);
      return new Event(position, Kind.INPUT, input.trigger(), PartitionUpdate.encode(bytes));
    }

    public int bytes() { return WorkerPreparationCodec.write(this).getBytes(UTF_8).length; }
  }

  public record Candidate<S>(S state, Step step) {
    public Candidate { List.of(state, step); }
  }

  @FunctionalInterface
  public interface Processor<S> {
    /** 每次只执行队首一笔。只读前一候选，失败则整批作废，不能自行安装状态或外发。 */
    Candidate<S> apply(S previous, Event event);
  }

  public enum Admission { ACCEPTED, FULL, TOO_LARGE, GAP, MISROUTED, FENCED, STOPPED }
  public enum Phase {
    IDLE, READY, COMPUTING, STAGING, SUBMITTING, THROTTLED, UNKNOWN, FAILED, CANCELLED, RETIRED, PAUSED
  }

  public record Status<S>(Phase phase, boolean cancelling, Boundary head, S committed,
                          int items, long bytes, long oldestNanos, Attempt pending, Throwable failure) {}

  private record Queued(Event event, int bytes, long admitted) {}

  private final class Lane {
    final Permit permit;
    final Identity stateVersion;
    final Processor<S> processor;
    final Consumer<PartitionBatch> retain;
    final PartitionJournal journal;
    final PartitionProjection projection;
    final PartitionRotation<Lane>.Run run;
    final ArrayDeque<Queued> inputs = new ArrayDeque<>();
    Event expiry;
    Boundary head;
    S committed;
    long tail;
    long bytes;
    Phase phase = Phase.IDLE;
    volatile boolean cancelling;
    Throwable failure;
    Attempt pending;
    S candidate;
    int count;

    Lane(Permit permit, Boundary head, Identity stateVersion, S state, Quota quota,
         Processor<S> processor, Consumer<PartitionBatch> retain, PartitionJournal journal,
         PartitionProjection projection) {
      this.permit = permit;
      this.head = head;
      this.stateVersion = stateVersion;
      this.committed = state;
      this.tail = head.nextPosition();
      this.processor = processor;
      this.retain = retain;
      this.journal = journal;
      this.projection = projection;
      this.run = rotation.register(permit.partition(), quota);
    }

    void ready() {
      if (projection != null && !projection.canAdvance(head)) {
        phase = Phase.PAUSED;
      } else if (inputs.isEmpty()) {
        phase = Phase.IDLE;
      } else {
        phase = Phase.READY;
        run.enqueue(this);
      }
    }

    void discard(int size) {
      for (int i = 0; i < size; i++) {
        var queued = inputs.removeFirst();
        if (queued.event() == expiry) expiry = null;
        int released = queued.bytes();
        bytes -= released;
        totalBytes -= released;
        totalItems--;
      }
    }

    void settle(Outcome outcome) {
      if (outcome == Outcome.COMMITTED) {
        committed = candidate;
        head = pending.result();
        discard(count);
      }
      candidate = null;
      pending = null;
      count = 0;
    }

    void stop() {
      discard(inputs.size());
      phase = Phase.CANCELLED;
    }
  }

  private final Limits limits;
  private final Routing routing;
  private final Map<Partition, Lane> lanes = new HashMap<>();
  private final PartitionRotation<Lane> rotation = new PartitionRotation<>();
  private final ThreadPoolExecutor compute;
  private final ThreadPoolExecutor io;
  private int calculating;
  private int reserved;
  private int totalItems;
  private long totalBytes;
  private boolean closed;

  public PartitionScheduler(Limits limits, Routing routing) {
    this.limits = Objects.requireNonNull(limits);
    this.routing = Objects.requireNonNull(routing);
    compute = pool("worker-compute-", limits.computeThreads(), limits.computeThreads());
    io = pool("worker-commit-", limits.ioThreads(), limits.ioThreads() + limits.ioQueue());
  }

  private static ThreadPoolExecutor pool(String name, int threads, int slots) {
    var sequence = new AtomicInteger();
    // 首次领取可能来自带插件上下文的线程。共享池不继承其加载器或本地状态。
    return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(slots), task -> {
          var thread = new Thread(null, task, name + sequence.incrementAndGet(), 0, false);
          thread.setContextClassLoader(PartitionScheduler.class.getClassLoader());
          return thread;
        });
  }

  /** retain 在提交池中先持久保留原输入与原尝试，失败不得发送。会话由宿主独占并在停稳后关闭。 */
  public void register(Permit permit, Boundary head, Identity stateVersion, S state, Quota quota,
                       Processor<S> processor, Consumer<PartitionBatch> retain, PartitionJournal journal) {
    register(permit, head, stateVersion, state, quota, processor, retain, journal, null);
  }

  /** 只在接管时调用。解码在调度锁外完成，初始位置与状态必须取自同一个已核实的分区头。 */
  public void registerRecovered(PartitionProjection projection, Function<PartitionSnapshot, S> decode,
                                Quota quota, Processor<S> processor, Consumer<PartitionBatch> retain) {
    var base = projection.restored();
    var state = decode.apply(base);
    if (!base.at().equals(projection.journal().head())) throw new IllegalStateException("WORKER_HEAD_CHANGED");

    register(projection.owner(), base.at(), base.stateVersion(), state, quota, processor, retain,
        projection.journal(), projection);
  }

  private synchronized void register(Permit permit, Boundary head, Identity stateVersion, S state, Quota quota,
                                     Processor<S> processor, Consumer<PartitionBatch> retain,
                                     PartitionJournal journal, PartitionProjection projection) {
    List.of(stateVersion, state, quota, processor, retain, journal);
    var previous = lanes.get(permit.partition());
    if (closed || !permit.partition().equals(head.partition())
        || (previous == null && lanes.size() >= limits.partitions())) {
      throw new IllegalStateException("WORKER_REGISTRATION_DENIED");
    }

    // 只在旧许可已停稳且无未决批时换代。不能靠更高代次覆盖本机仍未查清的尝试。
    if (previous != null && ((previous.phase != Phase.RETIRED && previous.phase != Phase.CANCELLED)
        || permit.ownerEpoch() <= previous.permit.ownerEpoch() || !previous.head.equals(head)
        || !previous.stateVersion.equals(stateVersion))) {
      throw new IllegalStateException("WORKER_TAKEOVER_DENIED");
    }

    var lane = new Lane(permit, head, stateVersion, state, quota, processor, retain, journal, projection);
    lanes.put(permit.partition(), lane);
    lane.ready();
  }

  /** 投影追平或恢复额度后由宿主唤醒，保留排队责任，禁止唤醒 UNKNOWN 或已撤销的分区。 */
  public synchronized Phase resumeProjection(Permit permit) {
    var lane = require(permit);
    if (lane.phase == Phase.PAUSED) {
      lane.ready();
      dispatch();
    }
    return lane.phase;
  }

  private synchronized void projected(Lane lane) {
    if (lanes.get(lane.permit.partition()) == lane) resumeProjection(lane.permit);
  }

  /** 仅 ACCEPTED 转移本地排队责任，不能凭此确认共享来源位置。拒绝时由上游保留原位置。 */
  public Admission offer(Permit permit, Event event) {
    return offer(permit, event, false);
  }

  private Admission offer(Permit permit, Event event, boolean expiry) {
    var id = permit.partition();
    var owner = routing.partition(id.spaceId(), id.runScope(), id.version(), id.stageId(), event.trigger().groupId());
    if (!id.partitionId().equals(owner)) return Admission.MISROUTED;
    int bytes = event.bytes();

    synchronized (this) {
      var lane = lanes.get(id);
      if (lane == null || !permit.equals(lane.permit)) return Admission.FENCED;
      if (!expiry && event.kind() == Kind.TIMER && lane.journal.pointTimer(event.trigger()))
        throw new IllegalArgumentException("POINT_TIMER_RESERVED");
      if (closed || lane.cancelling || lane.phase == Phase.FAILED
          || lane.phase == Phase.UNKNOWN || lane.phase == Phase.RETIRED) return Admission.STOPPED;
      if (lane.phase == Phase.PAUSED || lane.phase == Phase.THROTTLED) return Admission.FULL;
      if (event.position() != lane.tail) return Admission.GAP;
      if (bytes > limits.batch().bytes() || bytes > limits.worker().bytes()
          || bytes > limits.partition().bytes()) return Admission.TOO_LARGE;
      if (limits.worker().full(totalItems, totalBytes, bytes)
          || limits.partition().full(lane.inputs.size(), lane.bytes, bytes)) return Admission.FULL;

      lane.inputs.addLast(new Queued(event, bytes, System.nanoTime()));
      if (expiry) lane.expiry = event;
      if (event.kind() == Kind.INPUT) lane.tail++;
      lane.bytes += bytes;
      totalBytes += bytes;
      totalItems++;
      if (lane.phase == Phase.IDLE) {
        lane.ready();
        dispatch();
      }
      return Admission.ACCEPTED;
    }
  }

  /** 只在原快照仍生效时向真实队尾投一个时钟动作。前序输入可能撤销该登记，计算时再核对代次。 */
  synchronized Admission offerClock(Permit permit, S observed, Event event) {
    var lane = require(permit);
    if (event.kind() != Kind.TIMER || lane.journal.pointTimer(event.trigger()))
      throw new IllegalArgumentException("WORKER_CLOCK_EVENT_INVALID");
    if (lane.committed != observed || lane.expiry != null) return Admission.FULL;

    return offer(permit, new Event(lane.tail, Kind.TIMER, event.trigger(), event.source()), true);
  }

  /** 宿主持有时钟池和返回的任务。撤权、路由或容量配置错误停止时钟并由宿主查证，换权前取消任务。 */
  public ScheduledFuture<?> startPointClock(Permit permit, ScheduledExecutorService clockPool,
                                             Clock clock, Duration interval) {
    Objects.requireNonNull(clock);
    return clockPool.scheduleWithFixedDelay(() -> {
      var admission = expirePoints(permit, clock.instant());
      if (admission.isPresent() && admission.get() != Admission.ACCEPTED && admission.get() != Admission.FULL)
        throw new IllegalStateException("POINT_TIMER_" + admission.get());
    }, 0, interval.toNanos(), TimeUnit.NANOSECONDS);
  }

  /** 每分区最多排一个到期动作。其他键持续输入时也能排到队尾，前序输入替换样本时由计算池撤销。 */
  public Optional<Admission> expirePoints(Permit permit, Instant now) {
    Lane lane;
    synchronized (this) {
      lane = require(permit);
      if (lane.expiry != null || lane.cancelling || lane.phase == Phase.UNKNOWN
          || lane.phase == Phase.RETIRED || lane.phase == Phase.FAILED) return Optional.empty();
    }
    var due = lane.journal.duePoint(now);
    if (due.isEmpty()) return Optional.empty();
    var step = due.get();
    synchronized (this) {
      if (lane != require(permit) || lane.expiry != null) return Optional.empty();
      var event = new Event(lane.tail, step.kind(), step.trigger(), step.source());
      return Optional.of(offer(permit, event, true));
    }
  }

  private void dispatch() {
    while (!closed && calculating < limits.computeThreads() && reserved < limits.ioThreads() + limits.ioQueue()) {
      var lane = rotation.claim();
      if (lane == null) return;
      // 队列等待期间投影可能已失权或发生冲突，领取前再核对，不能带着旧许可计算。
      if (lane.projection != null && !lane.projection.canAdvance(lane.head)) {
        lane.run.release();
        lane.phase = Phase.PAUSED;
        continue;
      }
      lane.phase = Phase.COMPUTING;
      calculating++;
      reserved++;
      compute.execute(() -> calculate(lane));
    }
  }

  /** 只借用连续前缀。计算中、等待提交和结果未知的输入均计入队列上限。 */
  private synchronized List<Event> prefix(Lane lane) {
    var events = new ArrayList<Event>();
    var keys = new HashSet<Identity>();
    long bytes = 0;
    for (var item : lane.inputs) {
      var event = item.event();
      if (limits.batch().full(events.size(), bytes, item.bytes())
          || (event.kind() == Kind.TIMER && !events.isEmpty())
          || (!limits.sequentialKeys() && !keys.add(event.trigger().groupId()))) break;
      events.add(event);
      bytes += item.bytes();
      if (event.kind() == Kind.TIMER) break;
    }
    return events;
  }

  private void calculate(Lane lane) {
    var state = lane.committed;
    PartitionBatch batch;
    Attempt attempt;
    try {
      var events = prefix(lane);
      var steps = new ArrayList<Step>();
      long start = System.nanoTime();
      for (var event : events) {
        if (lane.cancelling) break;
        // 点到期只占提交顺序，保留算子状态，不重跑上游或生成 HTTP 责任。
        if (event.kind() == Kind.TIMER && lane.journal.pointTimer(event.trigger())) {
          var update = WorkerPreparationCodec.read(PartitionUpdate.decode(event.source()), PointUpdate.class);
          if (!lane.journal.currentPointTimer(event.trigger(), update)) {
            discardReplacedTimer(lane);
            return;
          }
          steps.add(new Step(event.position(), event.kind(), event.trigger(), event.source(),
              List.of(), List.of(update), List.of(), List.of()));
          continue;
        }
        var result = lane.processor.apply(state, event);
        var step = result.step();
        if (step.position() != event.position() || step.kind() != event.kind()
            || !step.trigger().equals(event.trigger()) || !step.source().equals(event.source())) {
          throw new IllegalArgumentException("WORKER_STEP_MISMATCH");
        }
        steps.add(step);
        state = result.state();
        if (System.nanoTime() - start >= limits.quantum().toNanos()) break;
      }

      if (lane.cancelling) {
        finishCalculation(lane, null);
        return;
      }
      batch = lane.journal.preparePoints(new PartitionBatch(lane.permit, lane.head,
          new Identity(UUID.randomUUID().toString()), lane.stateVersion, steps));
      // 输入可以很小，算子输出却可能膨胀。拒绝无法回放的超限候选，避免占用提交队列。
      if (WorkerPreparationCodec.write(batch).getBytes(UTF_8).length > WorkerPreparationCodec.MAX_BYTES) {
        throw new IllegalArgumentException("WORKER_BATCH_TOO_LARGE");
      }
      attempt = batch.reference();
    } catch (RuntimeException | Error failure) {
      finishCalculation(lane, failure);
      if (failure instanceof Error fatal) throw fatal;
      return;
    }

    synchronized (this) {
      if (lane.cancelling) {
        finishCalculation(lane, null);
        return;
      }

      lane.phase = Phase.STAGING;
      lane.pending = attempt;
      lane.candidate = state;
      lane.count = batch.steps().size();
      // 领取时已保留一个有界提交槽，最后一个槽归还前 close 不会关闭提交池。
      io.execute(() -> submit(lane, batch));
      calculating--;
      dispatch();
    }
  }

  private synchronized void finishCalculation(Lane lane, Throwable failure) {
    calculating--;
    finish(lane, Outcome.NOT_COMMITTED, failure);
  }

  /** 定时动作独占队首，未形成尝试且不推进输入位置。只归还本地排队和线程额度。 */
  private synchronized void discardReplacedTimer(Lane lane) {
    lane.discard(1);
    calculating--;
    reserved--;
    lane.run.release();
    if (lane.cancelling) lane.stop();
    else lane.ready();
    if (closed && reserved == 0) io.shutdown();
    dispatch();
  }

  private void submit(Lane lane, PartitionBatch batch) {
    Outcome outcome = Outcome.NOT_COMMITTED;
    Throwable failure = null;
    try {
      if (lane.cancelling) return;
      lane.journal.checkCapacity(batch);
      lane.retain.accept(batch);
      synchronized (this) {
        if (lane.cancelling) return;
        // 从这里起取消只能等待实际决定。日志仍在事务边界内复核写权与接管材料。
        lane.phase = Phase.SUBMITTING;
      }

      outcome = Outcome.UNKNOWN;
      var decision = lane.journal.submit(batch);
      if (!lane.pending.equals(decision.attempt())) throw new IllegalStateException("WORKER_ATTEMPT_MISMATCH");
      outcome = Objects.requireNonNull(decision.outcome());
      if (outcome == Outcome.COMMITTED && lane.projection != null) {
        lane.projection.committed(() -> projected(lane));
      }
    } catch (RuntimeException | Error thrown) {
      failure = thrown;
      if (thrown instanceof Error fatal) throw fatal;
    } finally {
      finish(lane, outcome, failure);
    }
  }

  /** 唯一完成入口。未决仅释放线程和调度配额，原批次及快照留在本分区，禁止重投。 */
  private synchronized void finish(Lane lane, Outcome outcome, Throwable failure) {
    reserved--;
    lane.run.release();
    lane.failure = failure;
    if (failure instanceof HttpDelivery.Full) {
      lane.settle(Outcome.NOT_COMMITTED);
      if (lane.cancelling) lane.stop();
      else lane.phase = Phase.THROTTLED;
    } else if (outcome == Outcome.UNKNOWN) {
      lane.phase = Phase.UNKNOWN;
    } else {
      lane.settle(outcome);
      if (lane.cancelling) lane.stop();
      else if (outcome == Outcome.NOT_COMMITTED) lane.phase = Phase.FAILED;
      else lane.ready();
    }

    if (closed && reserved == 0) io.shutdown();
    dispatch();
  }

  /** 目标确认并释放额度后由宿主唤醒。原输入仍在队首，按已提交快照重新计算。 */
  public synchronized void resumeDelivery(Permit permit) {
    var lane = require(permit);
    if (lane.phase == Phase.THROTTLED && !lane.cancelling) {
      lane.failure = null;
      lane.ready();
      dispatch();
    }
  }

  /** 只接收受信宿主用新会话 lookup 得到的原尝试决定。已被隔离的旧许可永不再领取。 */
  public synchronized void resolve(Permit permit, Decision proof) {
    var lane = require(permit);
    if (lane.phase != Phase.UNKNOWN || !lane.pending.equals(proof.attempt())) {
      throw new IllegalStateException("WORKER_ATTEMPT_MISMATCH");
    }
    var outcome = Objects.requireNonNull(proof.outcome());
    if (outcome == Outcome.UNKNOWN) return;

    lane.settle(outcome);
    lane.discard(lane.inputs.size());
    lane.phase = lane.cancelling ? Phase.CANCELLED : Phase.RETIRED;
  }

  private Lane require(Permit permit) {
    var lane = lanes.get(permit.partition());
    if (lane == null || !lane.permit.equals(permit)) throw new IllegalStateException("WORKER_FENCED");
    return lane;
  }

  public synchronized Status<S> status(Permit permit) {
    var lane = require(permit);
    var first = lane.inputs.peekFirst();
    return new Status<>(lane.phase, lane.cancelling, lane.head, lane.committed, lane.inputs.size(),
        lane.bytes, first == null ? 0 : System.nanoTime() - first.admitted(), lane.pending, lane.failure);
  }

  /** 关闭准入，协作式取消。已接管但未提交的输入仍由上游可靠存储持有。 */
  public synchronized Phase cancel(Permit permit) {
    var lane = require(permit);
    lane.cancelling = true;
    if (lane.phase == Phase.READY) lane.run.remove(lane);
    if (lane.phase == Phase.READY || lane.phase == Phase.IDLE || lane.phase == Phase.FAILED
        || lane.phase == Phase.PAUSED || lane.phase == Phase.THROTTLED) lane.stop();
    return lane.phase;
  }

  /** 非阻塞停止，不打断事务。线程退出不代表未知批次已查清。 */
  @Override public synchronized void close() {
    closed = true;
    lanes.values().forEach(lane -> cancel(lane.permit));
    compute.shutdown();
    if (reserved == 0) io.shutdown();
  }

  public boolean awaitTermination(Duration timeout) throws InterruptedException {
    long start = System.nanoTime();
    return compute.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)
        && io.awaitTermination(timeout.toNanos() - (System.nanoTime() - start), TimeUnit.NANOSECONDS);
  }
}
