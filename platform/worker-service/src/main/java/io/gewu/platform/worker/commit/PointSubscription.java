package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/**
 * 下游运行的单点入口。受信宿主按冻结计划指定唯一目标，运行许可、目标归属由下游日志的 Access 复核。
 * 每个事件与对应阶段交接责任、游标同批提交。下游计算按原消息身份接手，禁止在此直接调用外部目标。
 */
public final class PointSubscription {
  private static final Identity SLOT = new Identity("point-subscription-v1");
  // 点流页可达千条，阶段消息和状态还会重复携带原文。为 Kafka 单条请求的批头、许可和摘要预留空间。
  private static final int STEP_BUDGET = 900 * 1024;

  public record Route(Partition producer, BusinessPointKey point, Revision binding,
                      Identity stage, Identity partition) {
    public Route {
      List.of(producer, point, binding, stage, partition);
      if (!producer.spaceId().equals(point.spaceId())) throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
    }
  }

  /** initial 只记录首次切点的状态。at 是本页冻结的生产者边界，confirmed 才是下游接管位置。 */
  public record Progress(Route route, long epoch, PointStream.Initial initial, Boundary at, long head,
                         long confirmed, long resumeAfter, long resumeThrough) {
    public Progress {
      // 首次绑定保持不变。接续只能来自同一生产日志已确认的新版边界。
      io.gewu.platform.plan.SamplingTransfer.resume(at, route.producer());
      if (!route.producer().equals(initial.at().partition())
          || epoch < 1 || initial.startAfter() < 0 || initial.startAfter() > confirmed || confirmed > head
          || resumeAfter < 0 || resumeAfter > confirmed || resumeThrough < resumeAfter || resumeThrough > head)
        throw new IllegalArgumentException("POINT_CURSOR_INVALID");
    }

    private Progress advance(Boundary cut, long end, long next) {
      return new Progress(route, epoch, initial, cut, end, next, resumeAfter, resumeThrough);
    }
  }

  /** 这里的区间是单点位置，不能混作分区批序或 Kafka offset。 */
  public static final class Gap extends IllegalStateException {
    public final BusinessPointKey point;
    public final long from;
    public final long through;

    Gap(BusinessPointKey point, long from, long through) {
      super("POINT_RETENTION_GAP " + point + " [" + from + "," + through + "]");
      this.point = point;
      this.from = from;
      this.through = through;
    }
  }

  private final PartitionJournal journal;
  private final Permit owner;
  private final Identity reader;
  private final Route route;
  private final Consumer<PartitionBatch> retain;
  private boolean stopped;

  /** retain 在提交前持久保管完整原尝试。未知时封存会话，由新代次查证原尝试后再接手。 */
  public PointSubscription(PartitionJournal journal, Permit owner, Route route, Consumer<PartitionBatch> retain) {
    this.journal = journal;
    this.owner = owner;
    this.reader = owner.partition().runScope();
    this.route = route;
    this.retain = Objects.requireNonNull(retain);
    if (!owner.partition().spaceId().equals(route.point().spaceId()) || reader.equals(route.producer().runScope()))
      throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
    journal.recoveryHead(owner);
  }

  public Optional<Progress> progress() {
    return Optional.ofNullable(journal.subscription(owner, route));
  }

  /** 收据只证明该订阅已接管到 confirmed。读取要复核实时读权，不能用历史授权展示首次切点的值。 */
  public record Receipt(Boundary consumer, Progress progress) {}

  public Receipt receipt(PointStream stream) {
    // 先在生产者锁内验证原切点，释放后再读消费者边界，禁止反向嵌套日志锁。
    var prior = progress().orElseThrow(() -> new IllegalStateException("POINT_SUBSCRIPTION_NOT_ATTACHED"));
    stream.cut(route, reader, prior);
    synchronized (journal) {
      var head = journal.recoveryHead(owner);
      if (!prior.equals(journal.subscription(owner, route))) throw new IllegalStateException("POINT_CURSOR_CHANGED");
      stream.requireRead(route, reader);
      return new Receipt(head, prior);
    }
  }

  /** 首次只登记最近状态，不生成输入。恢复显式要求原游标，绝不能在历史丢失时静默改为首次。 */
  public synchronized Progress start(PointStream stream, Instant now) {
    return attach(stream, Objects.requireNonNull(now), false);
  }

  public synchronized Progress resume(PointStream stream) {
    return attach(stream, null, true);
  }

  private Progress attach(PointStream stream, Instant now, boolean recovering) {
    var before = head();
    var prior = journal.subscription(owner, route);
    if (recovering != (prior != null)) throw new IllegalStateException("POINT_SUBSCRIPTION_MODE_MISMATCH");
    var cut = stream.cut(route, reader, prior);
    Progress next;
    if (recovering) {
      if (prior.epoch() == owner.ownerEpoch()) return prior;
      long end = read(stream, cut, prior.confirmed(), 1).head();
      next = new Progress(route, owner.ownerEpoch(), prior.initial(), cut, end,
          prior.confirmed(), prior.confirmed(), end);
    } else {
      var initial = stream.initialize(route.point(), reader, cut, now);
      next = new Progress(route, owner.ownerEpoch(), initial, cut, initial.startAfter(), initial.startAfter(), 0, 0);
    }

    return commit(stream, before, List.of(step(before.nextPosition(), next, null)), next);
  }

  /** 一次只取一页。先追平已冻结的头，再接新输入。即使同值或失效也占独立位置。 */
  public synchronized Progress poll(PointStream stream, int limit) {
    var before = head();
    var prior = journal.subscription(owner, route);
    if (prior == null || prior.epoch() != owner.ownerEpoch())
      throw new IllegalStateException("POINT_SUBSCRIPTION_NOT_ATTACHED");

    var latest = stream.cut(route, reader, prior);
    var cut = prior.confirmed() < prior.head() ? prior.at() : latest;
    var page = read(stream, cut, prior.confirmed(), limit);
    if (page.events().isEmpty()) return prior;

    var steps = new ArrayList<Step>();
    var next = prior;
    int remaining = STEP_BUDGET;
    for (var event : page.events()) {
      if (event.position() != next.confirmed() + 1) throw new IllegalStateException("POINT_WINDOW_GAP");
      var candidate = prior.advance(cut, page.head(), event.position());
      var input = step(Math.addExact(before.nextPosition(), steps.size()), candidate, event);
      remaining -= WorkerPreparationCodec.write(input).getBytes(UTF_8).length + 1;
      if (remaining < 0) {
        if (steps.isEmpty()) throw new IllegalArgumentException("POINT_INPUT_TOO_LARGE");
        break;
      }
      steps.add(input);
      next = candidate;
    }
    return commit(stream, before, steps, next);
  }

  private Boundary head() {
    if (stopped) throw new IllegalStateException("POINT_SUBSCRIPTION_PAUSED");
    return journal.recoveryHead(owner);
  }

  private PointStream.Page read(PointStream stream, Boundary cut, long after, int limit) {
    try {
      return stream.read(route.point(), reader, cut, after, limit);
    } catch (Gap gap) {
      stopped = true;
      throw gap;
    }
  }

  private Progress commit(PointStream stream, Boundary before, List<Step> steps, Progress next) {
    var batch = new PartitionBatch(owner, before, new Identity(UUID.randomUUID().toString()),
        journal.stateVersion(), steps);
    journal.checkCapacity(batch);
    stopped = true;
    retain.accept(batch);
    var result = journal.submit(batch, () -> stream.requireRead(route, reader));
    if (result.outcome() != Outcome.COMMITTED || !result.attempt().equals(batch.reference()))
      throw new IllegalStateException("POINT_SUBSCRIPTION_UNKNOWN");
    stopped = false;
    return next;
  }

  private static String encode(Object value) {
    return PartitionUpdate.encode(WorkerPreparationCodec.write(value).getBytes(UTF_8));
  }

  private static Step step(long position, Progress progress, PointEvent event) {
    var route = progress.route();
    var point = route.point();
    var producer = route.producer();
    var stream = new Identity(PlanningFingerprint.of("point-route-v1", List.of(
        producer.spaceId(), producer.runScope(), producer.version(), producer.stageId(), producer.partitionId(),
        point.assetId(), point.businessPointId(), route.binding(), route.stage(), route.partition())).value());
    var state = new Change(Store.STATE, point.assetId(), point.businessPointId(), SLOT, encode(progress));
    if (event == null) {
      // 初始和换代是控制动作，沿用不推进阶段位置的定时步骤编码。
      var trigger = new Trigger(SLOT, 0, progress.epoch(), stream, point.assetId());
      return new Step(position, Kind.TIMER, trigger, state.replacement(), List.of(state),
          List.of(), List.of(), List.of());
    }

    if (!point.equals(event.point()) || !route.binding().equals(event.binding())
        || progress.confirmed() != event.position()) throw new IllegalStateException("POINT_SOURCE_MISMATCH");
    var trigger = new Trigger(stream, 0, event.position(), event.eventId(), point.assetId());
    var source = encode(event);
    var input = new StageInput(route.stage(), route.partition(), trigger.triggerId(), source);
    return new Step(position, Kind.INPUT, trigger, source, List.of(state), List.of(), List.of(input), List.of());
  }

  static void rejectReserved(PartitionBatch batch) {
    for (var step : batch.steps())
      for (var change : step.changes())
        if (SLOT.equals(change.slot())) throw new IllegalArgumentException("POINT_CURSOR_RESERVED");
  }

  /** 只跟随已提交批重建。逐步比对原事件、交接目标和游标，禁止串点、重置和跳号。 */
  static final class Index {
    private final Map<BusinessPointKey, Progress> cursors = new HashMap<>();

    Progress find(Route route) {
      var current = cursors.get(route.point());
      if (current != null && !current.route().equals(route)) throw new IllegalStateException("POINT_ROUTE_CHANGED");
      return current;
    }

    void install(PartitionBatch batch) {
      for (var step : batch.steps()) {
        for (var change : step.changes()) {
          if (!SLOT.equals(change.slot())) continue;
          var next = WorkerPreparationCodec.read(PartitionUpdate.decode(change.replacement()), Progress.class);
          var prior = find(next.route());
          PointEvent event = null;
          Progress expected;
          if (step.kind() == Kind.INPUT) {
            if (prior == null || prior.epoch() != next.epoch() || next.head() < prior.head()
                || prior.confirmed() < prior.head() && (!prior.at().equals(next.at()) || prior.head() != next.head()))
              throw new IllegalStateException("POINT_WINDOW_GAP");
            event = WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), PointEvent.class);
            expected = prior.advance(next.at(), next.head(), prior.confirmed() + 1);
          } else if (prior == null) {
            var initial = next.initial();
            expected = new Progress(next.route(), next.epoch(), initial, initial.at(),
                initial.startAfter(), initial.startAfter(), 0, 0);
          } else {
            if (prior.epoch() >= next.epoch() || next.head() < prior.head())
              throw new IllegalStateException("POINT_CURSOR_REGRESSION");
            expected = new Progress(next.route(), next.epoch(), prior.initial(), next.at(), next.head(),
                prior.confirmed(), prior.confirmed(), next.head());
          }
          if (next.epoch() != batch.writer().ownerEpoch()
              || !next.route().point().spaceId().equals(batch.writer().partition().spaceId())
              || !step.equals(step(step.position(), expected, event)))
            throw new IllegalStateException("POINT_SUBSCRIPTION_CONFLICT");
          cursors.put(next.route().point(), next);
        }
      }
    }
  }
}
