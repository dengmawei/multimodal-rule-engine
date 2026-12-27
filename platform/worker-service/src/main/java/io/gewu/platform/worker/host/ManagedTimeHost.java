package io.gewu.platform.worker.host;

import static io.gewu.platform.contracts.RuntimeWindow.Domain.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.sdk.*;
import io.gewu.platform.sdk.ManagedCallbacks.Observation;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * 已获准分区的串行执行器。入口负责原位置去重、前缀证明和接管顺序，宿主只使用已核实的交接。
 * 返回值仅供同批下一步和提交编码使用。提交前不得安装，结果未知时由分区调度器冻结并查原批。
 */
public final class ManagedTimeHost implements AutoCloseable {
  public record Binding(ResolvedNode node, OperatorFactory factory, Map<Identity, ResourceSnapshot> resources,
                        Map<String, EventContract> inputs, Function<Frame, List<InputEvent>> decode,
                        Function<Action, Phase> phase, Consumer<Diagnostic> diagnose) {
    public Binding {
      List.of(node, factory, decode, phase, diagnose);
      resources = Map.copyOf(resources);
      inputs = Map.copyOf(inputs);
    }
  }

  /** 有序分支等可信进度或可靠截止。即时分支按已收顺序推进，不允许旧读数倒写当前值。 */
  public enum Mode { ORDERED, ON_RECEIPT }

  public record Route(IngressBranch branch, Mode mode, List<Identity> nodes, LongFunction<RuntimeWindow> windows) {
    public Route {
      List.of(branch, mode, windows);
      nodes = List.copyOf(nodes);
      if (nodes.isEmpty() || mode == Mode.ON_RECEIPT && branch.policy() != Policy.TIMELY)
        throw new IllegalArgumentException("MANAGED_ROUTE_INVALID");
    }

    boolean strict() { return branch.policy() == Policy.STRICT; }
    boolean autonomous() { return strict() || mode == Mode.ON_RECEIPT; }
  }

  /** 缓冲和动作按分区计，跨度按单分支计。一次标记必须在回调预算内完整排空才可推进。 */
  public record Limits(int branches, int items, long bytes, long spanMillis, int timers, int callbacks, int outputs) {
    public Limits {
      if (branches < 1 || items < 1 || bytes < 1 || spanMillis < 0 || timers < 1 || callbacks < 1 || outputs < 1)
        throw new IllegalArgumentException("MANAGED_LIMIT_INVALID");
    }
  }

  public record Pending(Frame frame, int bytes) {}
  public record BranchState(long sequence, Long closedThrough, Long lastTransition,
                            NavigableMap<Order, Pending> pending, Map<Identity, ManagedFrame> frames, Due nextClock) {
    public BranchState {
      pending = Collections.unmodifiableNavigableMap(new TreeMap<>(pending));
      frames = Map.copyOf(frames);
    }
  }

  public record Due(Identity branch, Action action) {}
  public record Snapshot(Partition partition, Map<Identity, BranchState> branches,
                         int items, long bytes, int timers, Due nextClock) {
    public Snapshot { branches = Map.copyOf(branches); }
  }

  public record Emission(ManagedFrame.Owner owner, Identity trigger, String port, OutputRecord value) {}
  public enum Decision { BUFFERED, ACCEPTED, LATE, CONTROL, FIRED, SUPERSEDED }
  public record Result(Snapshot state, Decision decision, List<Emission> outputs) {
    public Result { outputs = List.copyOf(outputs); }
  }
  private record Wake(Due due, long observedAtMillis) {}

  private final Partition partition;
  private final Limits limits;
  private final Map<Identity, ManagedNode> nodes = new LinkedHashMap<>();
  private final Map<Identity, Route> routes = new LinkedHashMap<>();
  private final Comparator<Action> order = Comparator.comparingLong(Action::dueMillis)
      .thenComparing(this::phase).thenComparing(a -> a.nodeId().value())
      .thenComparing(a -> a.key().domain().value()).thenComparing(a -> a.key().value().value())
      .thenComparing(a -> a.slot().value()).thenComparingLong(Action::generation);
  private boolean closed;

  public ManagedTimeHost(Partition partition, Limits limits, Set<String> available,
                         List<Binding> bindings, List<Route> plan) {
    this.partition = Objects.requireNonNull(partition);
    this.limits = Objects.requireNonNull(limits);
    if (plan.isEmpty() || plan.size() > limits.branches()) throw new IllegalArgumentException("MANAGED_BRANCH_LIMIT");
    for (var binding : bindings) {
      var node = new ManagedNode(partition, binding, available);
      if (nodes.putIfAbsent(binding.node().nodeId(), node) != null)
        throw new IllegalArgumentException("MANAGED_DUPLICATE_NODE");
    }

    // 状态地址没有分支字段，同节点同键不能同时绑定两条时效不同的路由。
    var owners = new HashSet<ManagedFrame.Owner>();
    for (var route : plan) {
      var branch = route.branch();
      if (!partition.spaceId().equals(branch.stream().spaceId())
          || routes.putIfAbsent(branch.branchId(), route) != null)
        throw new IllegalArgumentException("MANAGED_ROUTE_INVALID");
      for (var id : route.nodes()) {
        var node = nodes.get(id);
        if (node == null || !owners.add(node.empty(branch.subject()).owner())
            || !route.strict() && node.profile.supports(EVENT_TIME))
          throw new IllegalArgumentException("MANAGED_ROUTE_OWNER");
      }
    }

    try {
      nodes.values().forEach(ManagedNode::open);
    } catch (RuntimeException | Error failure) {
      try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  public Snapshot empty() { return new Snapshot(partition, Map.of(), 0, 0, 0, null); }

  /** 提交层必须编码候选状态、重排区、代次和输出责任。此处不替调用者制造空提交。 */
  public PartitionScheduler.Processor<Snapshot> processor(BiFunction<Event, Result, PartitionBatch.Step> encode) {
    Objects.requireNonNull(encode);
    return (previous, event) -> {
      var result = apply(previous, event);
      return new PartitionScheduler.Candidate<>(result.state(), encode.apply(event, result));
    };
  }

  public synchronized Result apply(Snapshot previous, Event event) {
    if (closed || !partition.equals(previous.partition())) throw new IllegalStateException("MANAGED_PARTITION_MISMATCH");
    if (event.kind() == PartitionBatch.Kind.TIMER) {
      var wake = WorkerPreparationCodec.read(PartitionUpdate.decode(event.source()), Wake.class);
      var action = wake.due().action();
      if (action.domain() != RUNTIME_CLOCK || wake.observedAtMillis() < action.dueMillis()
          || !trigger(action).equals(event.trigger()))
        throw new IllegalArgumentException("MANAGED_WAKE_MISMATCH");

      var work = new Work(previous, wake.due().branch(), wake.observedAtMillis());
      if (!work.route.autonomous() || !work.clocks.contains(action))
        return new Result(previous, Decision.SUPERSEDED, List.of());

      // 排队期间已有输入可能新增更早的动作。先按顺序补齐，期间原动作也可能被取消。
      while (work.clocks.contains(action)) work.fire(work.clocks.first());
      return work.finish(Decision.FIRED);
    }

    var frame = Frame.decode(event.source());
    var work = new Work(previous, frame.branchId(), frame.recordedAtMillis());
    ManagedIngressChecks.require(work.route, work.before, event.trigger(), frame);
    work.sequence = frame.takeoverSeq();
    if (frame.action() == BranchTimeline.Action.DATA) return work.receive(frame, event);

    if (frame.marker() != null) work.advance(frame.closedThrough());
    return work.finish(Decision.CONTROL);
  }

  /** 机组派生边只接收已确认的有序前缀。沿用原证明的时刻和全部设备位置，不为事件伪造采样报。 */
  synchronized Result confirmed(Snapshot previous, AlarmBatch batch) {
    if (closed || !partition.equals(previous.partition())) throw new IllegalStateException("MANAGED_PARTITION_MISMATCH");
    var marker = batch.marker();
    var work = new Work(previous, marker.branchId(), marker.recordedAtMillis());
    var branch = work.route.branch();
    if (!work.route.strict() || branch.progress() != ProgressSource.VERIFIED_MARKER
        || marker.action() != BranchTimeline.Action.PROGRESS || marker.marker() == null
        || work.route.nodes().size() != 1 || !work.pending.isEmpty())
      throw new SecurityException("TRUSTED_PROGRESS_REQUIRED");
    ManagedIngressChecks.require(work.route, work.before, new Trigger(branch.stream().sourceInstanceId(),
        branch.inputs().get(0).lane().partition(), marker.takeoverSeq(), AlarmBatch.trigger(marker), branch.subject()), marker);

    work.sequence = marker.takeoverSeq();
    work.target = marker.closedThrough();
    var id = work.route.nodes().get(0);
    var node = nodes.get(id);
    for (var item : batch.items()) {
      long time = item.event().eventTime().instant().toEpochMilli();
      if (time > work.target || work.through != null && time < work.through
          || work.lastTransition != null && time < work.lastTransition)
        throw new IllegalArgumentException("MANAGED_INGRESS_ORDER");
      work.drainTimers(work.events, time);
      var state = work.frames.computeIfAbsent(id, ignored -> node.empty(branch.subject()));
      if (++work.calls > limits.callbacks()) throw new IllegalStateException("MANAGED_CALLBACK_LIMIT");
      var observation = new Observation(work.clock, work.through, work.target);
      var next = node.transfer(work.route, state, observation, item, work.outputs, limits.outputs());
      work.replace(state, next, null);
      work.lastTransition = time;
    }
    work.advance(marker.closedThrough());
    return work.finish(Decision.CONTROL);
  }

  private Phase phase(Action action) { return nodes.get(action.nodeId()).phase(action); }

  private Trigger trigger(Action action) {
    return new Trigger(partition.stageId(), 0, action.generation(),
        RuntimeIdentities.actionId(partition, action), action.key().value());
  }

  /** 虚拟时间和真实时钟使用相同原文。每次只投一个已提交动作，过期代次由计算线程再次核对。 */
  public Optional<Event> wake(Snapshot state, long position, long now) {
    if (!partition.equals(state.partition())) throw new IllegalArgumentException("MANAGED_PARTITION_MISMATCH");
    var due = state.nextClock();
    if (due == null || due.action().dueMillis() > now) return Optional.empty();
    var bytes = WorkerPreparationCodec.write(new Wake(due, now)).getBytes(UTF_8);
    return Optional.of(new Event(position, PartitionBatch.Kind.TIMER, trigger(due.action()), PartitionUpdate.encode(bytes)));
  }

  /** 共享时钟池由宿主持有，换权前撤销任务。满队列下一轮重试，旧许可不得唤醒新会话。 */
  public ScheduledFuture<?> startClock(PartitionScheduler<Snapshot> scheduler, PartitionCommit.Permit permit,
                                       ScheduledExecutorService pool, Clock clock, Duration interval) {
    var p = permit.partition();
    if (!partition.equals(new Partition(p.spaceId(), p.runScope(), p.version(), p.stageId(), p.partitionId())))
      throw new IllegalArgumentException("MANAGED_PARTITION_MISMATCH");

    return pool.scheduleWithFixedDelay(() -> {
      var status = scheduler.status(permit);
      var state = status.committed();
      wake(state, status.head().nextPosition(), clock.millis()).ifPresent(event -> {
        var admission = scheduler.offerClock(permit, state, event);
        if (admission != PartitionScheduler.Admission.ACCEPTED && admission != PartitionScheduler.Admission.FULL)
          throw new IllegalStateException("MANAGED_CLOCK_" + admission);
      });
    }, 0, interval.toNanos(), TimeUnit.NANOSECONDS);
  }

  @Override public synchronized void close() {
    closed = true;
    var reverse = new ArrayList<>(nodes.values());
    Collections.reverse(reverse);
    RuntimeException failure = null;
    for (var node : reverse) {
      try { node.close(); } catch (RuntimeException ex) {
        if (failure == null) failure = ex;
        else failure.addSuppressed(ex);
      }
    }
    if (failure != null) throw failure;
  }

  /** 每次只复制当前分支。候选按步骤串接，同批可见。任何异常都不改变原快照。 */
  private final class Work {
    final Snapshot previous;
    final Route route;
    final BranchState before;
    final long clock;
    final Map<Identity, ManagedFrame> frames;
    final NavigableMap<Order, Pending> pending;
    final NavigableSet<Action> events = new TreeSet<>(order);
    final NavigableSet<Action> clocks = new TreeSet<>(order);
    final List<Emission> outputs = new ArrayList<>();
    long sequence;
    Long through;
    Long lastTransition;
    Long target;
    int items;
    long bytes;
    int timers;
    int calls;

    Work(Snapshot previous, Identity branchId, long clock) {
      this.previous = previous;
      this.clock = clock;
      route = routes.get(branchId);
      if (route == null) throw new IllegalArgumentException("MANAGED_BRANCH_UNKNOWN");

      before = previous.branches().getOrDefault(branchId,
          new BranchState(0, null, null, new TreeMap<>(), Map.of(), null));
      pending = new TreeMap<>(before.pending());
      frames = new HashMap<>(before.frames());
      sequence = before.sequence();
      through = before.closedThrough();
      lastTransition = before.lastTransition();
      items = previous.items();
      bytes = previous.bytes();
      timers = previous.timers();
      frames.values().forEach(frame -> frame.timers().values().forEach(r -> index(r.action()).add(r.action())));
    }

    NavigableSet<Action> index(Action action) { return action.domain() == EVENT_TIME ? events : clocks; }

    Result receive(Frame frame, Event event) {
      var key = frame.reading().order();
      if (through != null && key.timeMillis() < through
          || lastTransition != null && key.timeMillis() < lastTransition)
        return finish(Decision.LATE);

      if (route.mode() == Mode.ON_RECEIPT) {
        if (key.timeMillis() > clock) throw new IllegalArgumentException("MANAGED_FUTURE_READING");
        drainTimers(clocks, key.timeMillis());
        update(frame, key.timeMillis());
        return finish(Decision.ACCEPTED);
      }

      int size = event.bytes();
      if (items >= limits.items() || size > limits.bytes() - bytes)
        throw new IllegalStateException("MANAGED_BUFFER_FULL");
      pending.put(key, new Pending(frame, size));
      long first = pending.firstKey().timeMillis();
      if (first <= Long.MAX_VALUE - limits.spanMillis() && pending.lastKey().timeMillis() > first + limits.spanMillis())
        throw new IllegalStateException("MANAGED_BUFFER_SPAN");
      items++;
      bytes += size;
      return finish(Decision.BUFFERED);
    }

    /** W 仅封闭严格早于它的输入。窗尾和持续区间可在 W 处结算，瞬时快照要等同刻更新齐备。 */
    void advance(long boundary) {
      var queue = route.strict() ? events : clocks;
      if (route.strict()) target = boundary;
      while (!pending.isEmpty() && pending.firstKey().timeMillis() < boundary) {
        var next = pending.pollFirstEntry();
        var time = next.getKey().timeMillis();
        drainTimers(queue, time);
        update(next.getValue().frame(), time);
        items--;
        bytes -= next.getValue().bytes();
      }

      drainTimers(queue, boundary);
      through = boundary;
    }

    void drainTimers(NavigableSet<Action> queue, long boundary) {
      // 每次重新取最早动作。新读数可取消旧动作，到期回调也可生成中间边界。
      while (!queue.isEmpty()) {
        var next = queue.first();
        if (next.dueMillis() > boundary || next.dueMillis() == boundary && phase(next) == Phase.SNAPSHOT) break;
        fire(next);
      }
    }

    void update(Frame frame, long time) {
      var sample = frame.sample();
      for (var id : route.nodes()) {
        var node = nodes.get(id);
        var state = frames.computeIfAbsent(id, ignored -> node.empty(frame.subject()));
        var trigger = RuntimeIdentities.sampling(sample, state.owner().key().domain(), List.of()).triggerId();
        invoke(node, state, trigger, frame, sample, null);
      }
      lastTransition = time;
    }

    void fire(Action action) {
      invoke(nodes.get(action.nodeId()), frames.get(action.nodeId()),
          RuntimeIdentities.actionId(partition, action), null, null, action);
      // 即时分支已按收到的证据作出决定，后到的历史变化不能倒写。严格分支的等待超时不封闭事件。
      if (route.mode() == Mode.ON_RECEIPT && (lastTransition == null || lastTransition < action.dueMillis()))
        lastTransition = action.dueMillis();
    }

    void invoke(ManagedNode node, ManagedFrame state, Identity trigger,
                Frame frame, SamplingEvent sample, Action action) {
      if (++calls > limits.callbacks()) throw new IllegalStateException("MANAGED_CALLBACK_LIMIT");
      var observation = new Observation(clock, route.strict() ? through : null, target);
      var next = node.invoke(route, state, observation, trigger, frame, sample, action, outputs, limits.outputs());
      replace(state, next, action);
    }

    void replace(ManagedFrame state, ManagedFrame next, Action action) {
      if (state == next) throw new IllegalStateException("MANAGED_TIMER_NOT_DUE");

      // 同槽重设必须清除原代次。禁止回调重新登记已处理的同域边界，避免无限唤醒。
      timers -= state.timers().size();
      if (next.timers().size() > limits.timers() - timers) throw new IllegalStateException("MANAGED_PARTITION_TIMERS");
      timers += next.timers().size();
      state.timers().values().forEach(r -> index(r.action()).remove(r.action()));
      for (var registration : next.timers().values()) {
        var timer = registration.action();
        if (timer.generation() > state.lastGeneration()) {
          if (action != null && timer.domain() == action.domain() && timer.dueMillis() <= action.dueMillis())
            throw new IllegalStateException("MANAGED_TIMER_LOOP");
          if (timer.domain() == EVENT_TIME && through != null && (timer.dueMillis() < through
              || timer.dueMillis() == through && phase(timer) != Phase.SNAPSHOT && target == null))
            throw new IllegalStateException("MANAGED_TIMER_BEHIND_PROGRESS");
        }
        index(timer).add(timer);
      }
      frames.put(next.owner().nodeId(), next);
    }

    Result finish(Decision decision) {
      var branches = new HashMap<>(previous.branches());
      var branch = route.branch().branchId();
      var head = route.autonomous() && !clocks.isEmpty() ? new Due(branch, clocks.first()) : null;
      branches.put(branch, new BranchState(sequence, through, lastTransition, pending, frames, head));

      // 轮询只读分区最早动作，不扫描业务键。仅原最早动作被替换时重选。
      var earliest = previous.nextClock();
      if (earliest != null && earliest.branch().equals(branch) && !earliest.equals(head))
        earliest = branches.values().stream().map(BranchState::nextClock).filter(Objects::nonNull)
            .min(Comparator.comparing(Due::action, order)).orElse(null);
      else if (head != null && (earliest == null || order.compare(head.action(), earliest.action()) < 0))
        earliest = head;

      return new Result(new Snapshot(partition, branches, items, bytes, timers, earliest), decision, outputs);
    }
  }
}
