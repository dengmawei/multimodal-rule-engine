package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.SamplingTopology.*;
import io.gewu.platform.worker.ingress.*;

import java.util.*;
import java.util.function.Consumer;

/** 单个逻辑分区。先接入权威来源，再以本对象作为计算日志 Access，最后恢复并注册到共享调度池。 */
public final class SamplingStage implements PartitionJournal.Access, IngressTarget.Source {
  private record Address(Identity node, Identity key) {}
  private record Tick(Identity key, long at) {}
  private static final Identity SLOT = new Identity("sampling-node-v1");

  /** 执行池只交换不可变候选。输出策略的已提交时刻与最近值一起决定下一次动作，无独立易失游标。 */
  public static final class State {
    private final Map<Address, Change> cells;
    private final Tick next;
    private State(Map<Address, Change> cells, Tick next) {
      this.cells = Map.copyOf(cells);
      this.next = next;
    }
  }

  public record Projection(PartitionProjection.Mirror mirror, java.util.concurrent.Executor executor, long maxLag) {}

  private final Permit permit;
  private final Boundary start;
  private final Consumer<Permit> authorize;
  private final SamplingTopology topology;
  private final Set<Identity> keys;
  private final Map<Identity, SamplingGroupRunner> runners = new HashMap<>();
  private final Map<Identity, OutputBranches> outputs = new HashMap<>();
  private long period;
  private PackageDigest binding;
  private MultiRoleSnapshot snapshot;
  private MultiRoleSnapshot.Resolver resolver;
  private IngressTarget.Source source;
  private IngressTarget cursor;
  private PartitionScheduler<State> pool;
  private volatile boolean stopped;

  SamplingStage(Permit permit, Boundary start, Consumer<Permit> authorize, SamplingTopology topology, Set<Identity> keys) {
    this.permit = permit;
    this.start = start;
    this.authorize = authorize;
    this.topology = topology;
    this.keys = Set.copyOf(keys);
  }

  public Permit permit() { return permit; }
  public Boundary start() { return start; }
  public Role role() { return topology.stage.role(); }

  void bind(NodeSpec spec, Manifest manifest, OperatorFactory factory, PassiveOperatorLoader.OwnedPreparation owner) {
    var node = spec.resolved();
    var context = new OperatorExecutionContext(permit.partition().runScope(), node, spec.resourceSnapshots());
    var loader = factory.getClass().getClassLoader();
    try (var invocation = new PluginInvocationScope(loader)) {
      var operator = Objects.requireNonNull(factory.create(node, context));
      PassiveOperatorLoader.holdPlugin(operator::close, loader, owner);
      operator.open();
      if (role() != Role.SINK) {
        if (role() == Role.SOURCE) binding = spec.resourceSnapshots().values().iterator().next().contentDigest();
        runners.put(node.nodeId(), new SamplingGroupRunner(manifest, node, context, operator,
            topology.contracts(node.nodeId())));
        return;
      }

      var resource = spec.resourceSnapshots().values().iterator().next();
      var edge = topology.incoming.get(0).edge();
      var input = new InputContracts.Binding(edge.edgeId(), edge.from().nodeId(), edge.from().portId().value(),
          edge.contract());
      var branch = new OutputBranches.Branch(node, resource, (ReceiptOutput) operator);
      for (var key : keys)
        outputs.put(key, new OutputBranches(permit.partition(), input, List.of(branch), key));
      if ("PERIODIC".equals(node.requirements().publicationProfile().value()))
        period = ((PublicValue.DecimalValue) node.canonicalConfig().value().values().get("periodMillis"))
            .value().longValueExact();
    }
  }

  public synchronized void connect(IngressRun ingress, MultiRoleSnapshot assets) {
    if (role() != Role.SOURCE || !binding.equals(assets.ref().contentDigest())
        || !permit.partition().spaceId().equals(assets.ref().spaceId()))
      throw new IllegalArgumentException("GRAPH_SOURCE_MISMATCH");
    attach(ingress);
    snapshot = assets;
    resolver = assets.resolver();
  }

  public synchronized void connect(StageInbox inbox) {
    if (role() == Role.SOURCE) throw new IllegalArgumentException("GRAPH_INBOX_MISMATCH");
    attach(inbox);
  }

  private void attach(IngressTarget.Source input) {
    if (stopped || source != null) throw new IllegalStateException("GRAPH_ALREADY_BOUND");
    input.requireTarget(permit.partition());
    source = input;
  }

  @Override public void requireWriter(Permit actual) {
    if (stopped || !permit.equals(actual)) throw new SecurityException("GRAPH_PERMIT_REVOKED");
    authorize.accept(actual);
  }

  @Override public void requireAccess() {
    requireWriter(permit);
    source.requireAccess();
  }

  @Override public void requireTarget(Partition target) {
    if (!permit.partition().equals(target)) throw new IllegalArgumentException("GRAPH_TARGET_MISMATCH");
    requireAccess();
    source.requireTarget(target);
  }

  @Override public Optional<Event> input(Partition target, long position) {
    requireTarget(target);
    var item = source.input(target, position);
    return role() == Role.SOURCE ? item : item.map(topology::project);
  }

  /** 与入队使用同一投影。事务复核只读取已接管的不可变输入，不能持有上游日志锁。 */
  @Override public void requireAccepted(PartitionBatch batch) {
    requireTarget(batch.writer().partition());
    for (var step : batch.steps()) {
      if (step.kind() == Kind.TIMER) continue;
      var expected = input(permit.partition(), step.position()).orElseThrow();
      if (!expected.source().equals(step.source()) || !expected.trigger().equals(step.trigger()))
        throw new IllegalStateException("GRAPH_SOURCE_CONFLICT");
    }
  }

  /** 先查证原尝试，再核对检查点及其后完整前缀。恢复不调用业务包，不重新派发已提交的交接或交付。 */
  public synchronized PartitionProjection register(PartitionScheduler<State> scheduler, Quota quota,
                                                    PartitionJournal journal, Checkpoint proof, byte[] checkpoint,
                                                    Optional<Attempt> original, Consumer<PartitionBatch> retain,
                                                    Projection config) {
    requireAccess();
    if (pool != null || !start.equals(journal.start()) || !SamplingGraph.VERSION.equals(journal.stateVersion()))
      throw new IllegalStateException("GRAPH_JOURNAL_MISMATCH");
    original.ifPresent(attempt -> {
      if (journal.lookup(attempt).outcome() == Outcome.UNKNOWN)
        throw new IllegalStateException("GRAPH_QUERY_REQUIRED");
    });
    var target = new IngressTarget(this, permit, journal);
    var projection = new PartitionProjection(journal, permit, proof, checkpoint,
        config.mirror(), config.executor(), config.maxLag());
    scheduler.registerRecovered(projection, this::restore, quota, this::apply, retain);
    pool = scheduler;
    cursor = target;
    return projection;
  }

  private State restore(PartitionSnapshot restored) {
    var cells = new HashMap<Address, Change>();
    for (var cell : restored.cells()) {
      if (!keys.contains(cell.key()) || cell.store() != Store.STATE || !topology.stage.nodeIds().contains(cell.node())
          || cells.put(new Address(cell.node(), cell.key()), cell) != null)
        throw new IllegalArgumentException("GRAPH_STATE_CONFLICT");
      if (role() == Role.SINK) outputs.get(cell.key()).policy(cell.node()).restore(cell);
      else runners.get(cell.node()).validate(decode(cell), cell.key());
    }
    return state(cells);
  }

  private static SamplingGroupRunner.Snapshot decode(Change cell) {
    if (!SLOT.equals(cell.slot())) throw new IllegalArgumentException("GRAPH_STATE_CONFLICT");
    return WorkerPreparationCodec.read(PartitionUpdate.decode(cell.replacement()), SamplingGroupRunner.Snapshot.class);
  }

  private State state(Map<Address, Change> cells) {
    Tick next = null;
    if (period > 0) {
      for (var cell : cells.values()) {
        var state = outputs.get(cell.key()).policy(cell.node()).restore(cell);
        if (state.latest() == null) continue;
        // 已接管的同刻数据先于快照。只有该时刻已经提交过 tick 才跳到下一周期。
        long clock = state.clock();
        long due = clock > 0 && clock % period == 0 && state.lastTick() < clock
            ? clock : Math.multiplyExact(Math.incrementExact(clock / period), period);
        if (next == null || due < next.at() || due == next.at() && cell.key().value().compareTo(next.key().value()) < 0)
          next = new Tick(cell.key(), due);
      }
    }
    return new State(cells, next);
  }

  /** 由宿主在交接线程轮询，即使没有输入也调用。周期分区按接管时刻归并，同刻已接管输入优先。 */
  public synchronized Optional<Admission> advance(long now) {
    requireAccess();
    var status = pool.status(permit);
    if (status.phase() == Phase.UNKNOWN || status.phase() == Phase.FAILED || status.cancelling()
        || status.phase() == Phase.RETIRED) return Optional.of(Admission.STOPPED);
    if (period > 0) {
      if (status.phase() != Phase.IDLE) return Optional.of(Admission.FULL);
      var next = status.committed().next;
      var position = status.head().nextPosition();
      if (next != null && next.at() <= now
          && input(permit.partition(), position).map(topology::clock).orElse(Long.MAX_VALUE) > next.at())
        return Optional.of(pool.offerClock(permit, status.committed(), timer(position, next)));
    }
    return cursor.offer(pool);
  }

  private Event timer(long position, Tick tick) {
    var policy = outputs.get(tick.key()).policy(topology.stage.nodeIds().get(0));
    return new Event(position, Kind.TIMER, policy.timer(tick.at()),
        PartitionUpdate.encode(WorkerPreparationCodec.write(tick).getBytes(UTF_8)));
  }

  private Candidate<State> apply(State previous, Event event) {
    requireAccess();
    var key = event.trigger().groupId();
    if (!keys.contains(key)) throw new IllegalArgumentException("GRAPH_KEY_MISMATCH");
    if (role() == Role.SINK) return publish(previous, event, key);
    if (event.kind() != Kind.INPUT) throw new IllegalArgumentException("GRAPH_TIMER_MISMATCH");

    var input = role() == Role.SOURCE ? topology.source(event, snapshot, resolver) : topology.receive(event);
    var cells = new HashMap<>(previous.cells);
    var changes = new ArrayList<Change>();
    var produced = new HashMap<PortRef, List<Produced>>();
    for (var node : topology.stage.nodeIds()) {
      var slots = input.inputs();
      if (!node.equals(topology.stage.nodeIds().get(0))) {
        var edge = topology.stage.internalEdges().stream().filter(e -> e.to().nodeId().equals(node))
            .findFirst().orElseThrow();
        slots = produced.getOrDefault(edge.from(), List.of()).stream()
            .map(row -> new InputEvent(edge.to().portId().value(), row.event())).toList();
        if (slots.isEmpty()) break;
      }
      var address = new Address(node, key);
      var before = Optional.ofNullable(cells.get(address)).map(SamplingStage::decode);
      var runner = runners.get(node);
      var clock = SamplingTopology.time(input.clock());
      var candidate = role() == Role.SOURCE ? runner.source(input.sample(), slots, clock, before)
          : runner.invoke(input.sample(), slots, clock, before, input.member());
      if (!candidate.state().values().isEmpty() || before.isPresent()) {
        var change = new Change(Store.STATE, node, key, SLOT,
            PartitionUpdate.encode(WorkerPreparationCodec.write(candidate.state()).getBytes(UTF_8)));
        cells.put(address, change);
        changes.add(change);
      }
      for (var output : candidate.outputs()) {
        var port = new PortRef(node, new Identity(output.portId()));
        var rows = produced.computeIfAbsent(port, ignored -> new ArrayList<>());
        rows.add(topology.produce(event.trigger(), port, rows.size(), output.value()));
      }
    }
    var downstream = topology.send(input, event.trigger(), produced);
    var step = new Step(event.position(), event.kind(), event.trigger(), event.source(), changes,
        List.of(), downstream, List.of());
    return new Candidate<>(state(cells), step);
  }

  private Candidate<State> publish(State previous, Event event, Identity key) {
    var node = topology.stage.nodeIds().get(0);
    var branch = outputs.get(key);
    var policy = branch.policy(node);
    var address = new Address(node, key);
    var prior = Optional.ofNullable(previous.cells.get(address)).map(policy::restore).orElseGet(policy::initial);
    io.gewu.platform.worker.publication.PublicationPolicy.Decision decision;
    if (event.kind() == Kind.TIMER) {
      if (previous.next == null || !event.equals(timer(event.position(), previous.next)))
        throw new IllegalArgumentException("GRAPH_TIMER_MISMATCH");
      decision = policy.tick(prior, previous.next.at());
    } else {
      var reading = topology.receive(event);
      if (reading.inputs().size() != 1) throw new IllegalArgumentException("GRAPH_SINGLE_RESULT_REQUIRED");
      var from = topology.incoming.get(0).edge().from();
      var id = permit.partition();
      var result = new Result(id.spaceId(), id.runScope(), from.nodeId(), event.trigger(), from.portId(), 0);
      // 积压交接只能更新后续周期，已登记的时刻不可倒写。
      decision = branch.accept(Map.of(node, prior), result, reading.inputs().get(0).event(),
          Math.max(prior.clock(), reading.clock())).decisions().get(node);
    }

    var cells = new HashMap<>(previous.cells);
    decision.changes().forEach(change -> cells.put(address, change));
    return new Candidate<>(state(cells), new Step(event.position(), event.kind(), event.trigger(), event.source(),
        decision.changes(), decision.points(), List.of(), decision.deliveries()));
  }

  synchronized void requireStopped() {
    if (pool == null) return;
    var phase = pool.status(permit).phase();
    if (phase != Phase.CANCELLED && phase != Phase.RETIRED && phase != Phase.UNKNOWN)
      throw new IllegalStateException("GRAPH_PARTITION_BUSY");
  }

  synchronized void stop() { stopped = true; }
}
