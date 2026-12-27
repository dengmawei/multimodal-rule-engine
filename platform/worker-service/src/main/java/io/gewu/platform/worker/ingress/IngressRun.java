package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SourceCatalog.DeviceKey;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.host.PartitionScheduler.Routing;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import java.time.Clock;
import java.util.*;
import java.util.function.Consumer;

/** 一个运行串行接管各来源分区。原文、过滤决定与全部目标责任同批提交，目标确认另由目标日志持有。 */
public final class IngressRun implements IngressTarget.Source {
  public static final Identity VERSION = new Identity("shared-ingress-v1");
  public static final Identity TIMED_VERSION = new Identity("shared-ingress-v2");

  @FunctionalInterface
  public interface Access {
    void require(Subscription subscription, Permit owner);
  }

  private record Route(Partition target, Trigger trigger) {}
  private record Transfer(Step step, List<Route> routes, Runnable install) {}
  private record Original(String source, Long received) {}

  private final Subscription subscription;
  private final Access access;
  private final Permit owner;
  private final PartitionJournal journal;
  private final Map<Identity, Partition> targets = new HashMap<>();
  private final Set<Partition> partitions;
  private final Map<SourceCatalog.Offset, Original> originals = new HashMap<>();
  private final BranchTimeline timeline;
  private final BranchTimeline.Authority authority;
  private final Clock clock;
  private final Map<Partition, List<Event>> inputs = new HashMap<>();
  private volatile Map<Integer, Long> next;
  private Boundary head;
  private volatile boolean stopped;

  /** 宿主先用更高代次隔离旧事务、查清保管的原尝试。重开逐条重建各目标有序前缀，禁止套用其他订阅的进度。 */
  public IngressRun(Subscription subscription, Routing routing, Access access,
                    Permit owner, PartitionJournal journal) {
    this(subscription, routing, access, owner, journal, null, Clock.systemUTC());
  }

  public IngressRun(Subscription subscription, Routing routing, Access access,
                    Permit owner, PartitionJournal journal, BranchTimeline.Authority authority, Clock clock) {
    this.subscription = subscription;
    this.clock = Objects.requireNonNull(clock);
    timeline = subscription.branches().isEmpty() ? null : new BranchTimeline(subscription);
    this.authority = timeline == null ? null : Objects.requireNonNull(authority);
    this.access = access;
    this.owner = owner;
    this.journal = journal;
    if (!subscription.ingress().equals(owner.partition()) || !subscription.start().equals(journal.start()))
      throw new IllegalArgumentException("INGRESS_JOURNAL_MISMATCH");
    requireAccess();

    var id = subscription.ingress();
    var stage = subscription.stage();
    var subjects = new HashSet<Identity>();
    subscription.subjects().values().forEach(subjects::addAll);
    for (var subject : subjects) {
      var partition = routing.partition(id.spaceId(), id.runScope(), id.version(), stage, subject);
      targets.put(subject, new Partition(id.spaceId(), id.runScope(), id.version(), stage, partition));
    }
    partitions = Set.copyOf(targets.values());

    next = subscription.starts();
    head = journal.start();
    var end = journal.recoveryHead(owner);
    while (head.commitSeq() < end.commitSeq()) {
      var batch = journal.committed(head.commitSeq() + 1);
      if (!batch.predecessor().equals(head) || !subscription.version().equals(batch.stateVersion())
          || batch.steps().size() != 1)
        throw new IllegalStateException("INGRESS_HISTORY_INVALID");

      var step = batch.steps().get(0);
      Read read = null;
      Transfer transfer;
      var bytes = PartitionUpdate.decode(step.source());
      if (timeline != null && step.kind() == Kind.TIMER) {
        transfer = controlTransfer(WorkerPreparationCodec.read(bytes, Recorded.class));
      } else {
        var cursor = cursor(step.trigger().sourcePartition());
        var receipt = timeline == null ? null : WorkerPreparationCodec.read(bytes, Receipt.class);
        var raw = KafkaPointReader.decode(receipt == null ? bytes : PartitionUpdate.decode(receipt.source()));
        read = new Read(cursor, step.trigger().offset(), raw, receipt == null ? null : receipt.firstReceivedAtMillis());
        transfer = route(read, receipt == null ? 0 : receipt.takenAtMillis());
      }
      if (!step.equals(transfer.step())) throw new IllegalStateException("INGRESS_HISTORY_CONFLICT");
      install(read, transfer, batch.reference().result());
    }
    if (!head.equals(end)) throw new IllegalStateException("INGRESS_HEAD_CONFLICT");
  }

  @Override public void requireAccess() {
    if (stopped) throw new IllegalStateException("INGRESS_RECOVERY_REQUIRED");
    access.require(subscription, owner);
  }

  Partition ingress() { return subscription.ingress(); }

  public Map<Integer, Long> next() {
    requireAccess();
    return next;
  }

  private Cursor cursor(int partition) {
    var position = next.get(partition);
    if (position == null) throw new IllegalArgumentException("INGRESS_PARTITION_UNKNOWN");
    return new Cursor(subscription.key(), partition, position);
  }

  public Request request(int partition) {
    requireAccess();
    return new Request(this, cursor(partition));
  }

  private Transfer route(Read read, long at) {
    var origin = read.report.offset();
    var id = subscription.ingress();
    var device = read.report.deviceId();
    var trigger = new Trigger(origin.source().sourceInstanceId(), origin.partition(),
        origin.position(), timeline == null ? device : new Identity("report"), id.stageId());
    if (timeline != null) {
      if (read.firstReceivedAtMillis == null || read.firstReceivedAtMillis > at)
        throw new IllegalArgumentException("INGRESS_RECEIPT_INVALID");
      var receipt = new Receipt(read.source, read.firstReceivedAtMillis, at);
      return timedTransfer(trigger, Kind.INPUT, BranchTimeline.encode(receipt),
          timeline.data(read, Math.incrementExact(head.commitSeq()), at));
    }
    var routes = new ArrayList<Route>();
    var messages = new ArrayList<StageInput>();

    for (var subject : subscription.subjects().getOrDefault(device, List.of())) {
      var target = targets.get(subject);

      // 单报交接沿用标准采样身份，原文可供目标解析。等齐策略由下游按冻结规则处理。
      var rule = new SamplingEvent.Rule(new DeviceKey(origin.source(), device), subject,
          SamplingEvent.Policy.PER_REPORT, read.report.points());
      var sample = new SamplingEvent(1, rule, List.of(read.report));
      var event = new Trigger(trigger.sourceInstance(), origin.partition(), origin.position(),
          SamplingEventJsonCodec.sampleGroupId(sample), subject);
      routes.add(new Route(target, event));
      messages.add(new StageInput(target.stageId(), target.partitionId(), event.triggerId(), read.source));
    }

    var step = new Step(head.nextPosition(), Kind.INPUT, trigger, read.source,
        List.of(), List.of(), messages, List.of());
    return new Transfer(step, routes, () -> {});
  }

  private Transfer controlTransfer(Recorded recorded) {
    long seq = Math.incrementExact(head.commitSeq());
    var trigger = new Trigger(subscription.key().stream().ref().sourceInstanceId(), 0, seq,
        new Identity("control"), subscription.ingress().stageId());
    return timedTransfer(trigger, Kind.TIMER, BranchTimeline.encode(recorded),
        timeline.control(recorded.control(), seq, recorded.takenAtMillis(), next));
  }

  private Transfer timedTransfer(Trigger trigger, Kind kind, String source, Candidate candidate) {
    var routes = new ArrayList<Route>();
    var messages = new ArrayList<StageInput>();
    for (var dispatch : candidate.messages()) {
      var branch = dispatch.branch();
      var target = targets.get(branch.subject());
      // 同一业务键上的多分支保留各自消息身份。数据按原报位置去重，控制动作只认原接管顺序。
      var item = PlanningFingerprint.of("branch-ingress", List.of(trigger.itemId(), branch.branchId()));
      var event = new Trigger(trigger.sourceInstance(), trigger.sourcePartition(), trigger.offset(),
          new Identity(item.value()), branch.subject());
      routes.add(new Route(target, event));
      messages.add(new StageInput(target.stageId(), target.partitionId(), event.triggerId(),
          BranchTimeline.encode(dispatch.frame())));
    }
    var step = new Step(head.nextPosition(), kind, trigger, source, List.of(), List.of(), messages, List.of());
    return new Transfer(step, routes, candidate.install());
  }

  public synchronized Status status(Identity branch) {
    requireAccess();
    if (timeline == null) throw new IllegalStateException("INGRESS_TIME_UNAVAILABLE");
    return timeline.status(branch, next);
  }

  /** 只允许宿主提交已核验的来源证明或分支截止。控制占提交序号，不占 Kafka 位点。 */
  public synchronized void control(Control command, Consumer<PartitionBatch> retain) {
    requireAccess();
    if (timeline == null) throw new IllegalStateException("INGRESS_TIME_UNAVAILABLE");
    if (!head.equals(journal.recoveryHead(owner))) throw new IllegalStateException("INGRESS_HEAD_CONFLICT");
    authority.require(subscription, owner, command);

    var transfer = controlTransfer(new Recorded(command, clock.millis()));
    submit(null, transfer, retain, command);
  }

  /** 只锁本运行的提交，不持有共享读取或目标调度锁。原尝试须在发送前持久保管，失联后整份会话停写。 */
  synchronized boolean commit(Read read, Consumer<PartitionBatch> retain) {
    requireAccess();
    var origin = read.report.offset();
    if (!head.equals(journal.recoveryHead(owner))) throw new IllegalStateException("INGRESS_HEAD_CONFLICT");
    var original = originals.get(origin);
    if (original != null) {
      if (!original.source().equals(read.source)
          || timeline != null && !Objects.equals(original.received(), read.firstReceivedAtMillis))
        throw new IllegalStateException("INGRESS_SOURCE_CONFLICT");
      return false;
    }
    if (!cursor(origin.partition()).equals(read.cursor)) throw new IllegalStateException("INGRESS_GAP");

    submit(read, route(read, clock.millis()), retain, null);
    return true;
  }

  private void submit(Read read, Transfer transfer, Consumer<PartitionBatch> retain, Control command) {
    var batch = new PartitionBatch(owner, head, new Identity(UUID.randomUUID().toString()),
        subscription.version(), List.of(transfer.step()));
    journal.checkCapacity(batch);
    retain.accept(batch);
    requireAccess();
    if (command != null) authority.require(subscription, owner, command);

    try {
      var decision = journal.submit(batch);
      if (decision.outcome() != Outcome.COMMITTED || !batch.reference().equals(decision.attempt()))
        throw new IllegalStateException("INGRESS_DECISION_UNKNOWN");

      install(read, transfer, decision.attempt().result());
    } catch (RuntimeException failure) {
      stopped = true;
      throw failure;
    }
  }

  private void install(Read read, Transfer transfer, Boundary result) {
    var positions = new HashMap<>(next);
    if (read != null) {
      originals.put(read.report.offset(), new Original(read.source, read.firstReceivedAtMillis));
      positions.put(read.cursor.partition(), Math.incrementExact(read.offset()));
    }

    synchronized (inputs) {
      transfer.install().run();
      for (int i = 0; i < transfer.routes().size(); i++) {
        var route = transfer.routes().get(i);
        var queue = inputs.computeIfAbsent(route.target(), ignored -> new ArrayList<>());
        queue.add(new Event(queue.size(), Kind.INPUT, route.trigger(), transfer.step().downstream().get(i).payload()));
      }
      head = result;
      next = Map.copyOf(positions);
    }
  }

  @Override public void requireTarget(Partition target) {
    requireAccess();
    if (!partitions.contains(target)) throw new IllegalArgumentException("INGRESS_TARGET_MISMATCH");
  }

  @Override public Optional<Event> input(Partition target, long position) {
    requireAccess();
    synchronized (inputs) {
      var queue = inputs.getOrDefault(target, List.of());
      return position >= queue.size() ? Optional.empty() : Optional.of(queue.get(Math.toIntExact(position)));
    }
  }

  /** 供目标日志的 Access.requireAccepted 在事务前后复核。仅准入由本入口独占的目标输入流。 */
  @Override public void requireAccepted(PartitionBatch batch) {
    var target = batch.writer().partition();
    requireTarget(target);
    for (var step : batch.steps()) {
      if (step.kind() == Kind.TIMER) continue;
      var expected = input(target, step.position());
      if (expected.isEmpty() || !expected.get().trigger().equals(step.trigger())
          || !expected.get().source().equals(step.source()))
        throw new IllegalStateException("INGRESS_TARGET_CONFLICT");
    }
  }
}
