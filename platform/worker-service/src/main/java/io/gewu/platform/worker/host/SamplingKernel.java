package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch.PointUpdate;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.SamplingTopology.*;

import io.gewu.platform.worker.host.SamplingStage.State;
import io.gewu.platform.worker.host.SamplingStage.Address;
import io.gewu.platform.worker.host.SamplingStage.Tick;
import java.util.*;

/** 两种日志共用同一套包实例与候选计算。这里没有写权、提交头或外发入口。 */
final class SamplingKernel {
  record Evaluation(State state, Reading reading, Map<PortRef, List<Produced>> produced,
                    List<Change> changes, List<PointUpdate> points, List<PartitionUpdate.Output> deliveries) {}

  private static final Identity SLOT = new Identity("sampling-node-v1");
  final Partition id;
  final SamplingTopology topology;
  private final Set<Identity> keys;
  private final Map<Identity, SamplingGroupRunner> runners = new HashMap<>();
  private final Map<Identity, OutputBranches> outputs = new HashMap<>();
  long period;
  private PackageDigest binding;
  private MultiRoleSnapshot snapshot;
  private MultiRoleSnapshot.Resolver resolver;

  SamplingKernel(Partition id, SamplingTopology topology, Set<Identity> keys) {
    this.id = id;
    this.topology = topology;
    this.keys = Set.copyOf(keys);
  }

  public Role role() { return topology.stage.role(); }
  Set<Identity> keys() { return keys; }

  void bind(NodeSpec spec, Manifest manifest, OperatorFactory factory, PassiveOperatorLoader.OwnedPreparation owner) {
    var node = spec.resolved();
    var context = new OperatorExecutionContext(id.runScope(), node, spec.resourceSnapshots());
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
        outputs.put(key, new OutputBranches(id, input, List.of(branch), key));
      if ("PERIODIC".equals(node.requirements().publicationProfile().value()))
        period = ((PublicValue.DecimalValue) node.canonicalConfig().value().values().get("periodMillis"))
            .value().longValueExact();
    }
  }

  void attach(MultiRoleSnapshot assets) {
    if (role() != Role.SOURCE || !binding.equals(assets.ref().contentDigest())
        || !id.spaceId().equals(assets.ref().spaceId()))
      throw new IllegalArgumentException("GRAPH_SOURCE_MISMATCH");
    snapshot = assets;
    resolver = assets.resolver();
  }

  State restore(Collection<Change> restored) {
    var cells = new HashMap<Address, Change>();
    for (var cell : restored) {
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
    var ticks = new ArrayList<Tick>();
    if (period > 0) {
      for (var cell : cells.values()) {
        var state = outputs.get(cell.key()).policy(cell.node()).restore(cell);
        if (state.latest() == null) continue;
        // 已接管的同刻数据先于快照。只有该时刻已经提交过 tick 才跳到下一周期。
        long clock = state.clock();
        long due = clock > 0 && clock % period == 0 && state.lastTick() < clock
            ? clock : Math.multiplyExact(Math.incrementExact(clock / period), period);
        ticks.add(new Tick(cell.key(), due));
      }
    }
    ticks.sort(Comparator.comparingLong(Tick::at).thenComparing(t -> t.key().value()));
    return new State(cells, ticks);
  }

  Event timer(long position, Tick tick) {
    var policy = outputs.get(tick.key()).policy(topology.stage.nodeIds().get(0));
    return new Event(position, Kind.TIMER, policy.timer(tick.at()),
        PartitionUpdate.encode(WorkerPreparationCodec.write(tick).getBytes(UTF_8)));
  }

  Evaluation evaluate(State previous, Event event, RuntimeCommit.Partition runtime) {
    var key = event.trigger().groupId();
    if (!keys.contains(key)) throw new IllegalArgumentException("GRAPH_KEY_MISMATCH");
    if (role() == Role.SINK) return publish(previous, event, key, runtime);
    if (event.kind() != Kind.INPUT) throw new IllegalArgumentException("GRAPH_TIMER_MISMATCH");

    var input = role() == Role.SOURCE ? topology.source(event, snapshot, resolver) : topology.receive(event);
    var cells = new HashMap<>(previous.cells);
    var changes = new ArrayList<Change>();
    var produced = new LinkedHashMap<PortRef, List<Produced>>();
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
      var before = Optional.ofNullable(cells.get(address)).map(SamplingKernel::decode);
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
    return new Evaluation(state(cells), input, produced, changes, List.of(), List.of());
  }

  private Evaluation publish(State previous, Event event, Identity key, RuntimeCommit.Partition runtime) {
    var node = topology.stage.nodeIds().get(0);
    var branch = outputs.get(key);
    var policy = branch.policy(node);
    var address = new Address(node, key);
    var prior = Optional.ofNullable(previous.cells.get(address)).map(policy::restore).orElseGet(policy::initial);
    Reading reading = null;
    io.gewu.platform.worker.publication.PublicationPolicy.Decision decision;
    if (event.kind() == Kind.TIMER) {
      if (previous.next == null || !event.equals(timer(event.position(), previous.next)))
        throw new IllegalArgumentException("GRAPH_TIMER_MISMATCH");
      decision = policy.tick(prior, previous.next.at());
    } else {
      reading = topology.receive(event);
      if (reading.inputs().size() != 1) throw new IllegalArgumentException("GRAPH_SINGLE_RESULT_REQUIRED");
      var from = topology.incoming.get(0).edge().from();
      var result = new Result(id.spaceId(), id.runScope(), from.nodeId(), event.trigger(), from.portId(), 0);
      // 积压交接只能更新后续周期，已登记的时刻不可倒写。
      decision = branch.accept(Map.of(node, prior), result, reading.inputs().get(0).event(),
          Math.max(prior.clock(), reading.clock()), runtime, topology.domain()).decisions().get(node);
    }

    var cells = new HashMap<>(previous.cells);
    decision.changes().forEach(change -> cells.put(address, change));
    return new Evaluation(state(cells), reading, Map.of(), decision.changes(), decision.points(), decision.deliveries());
  }
}
