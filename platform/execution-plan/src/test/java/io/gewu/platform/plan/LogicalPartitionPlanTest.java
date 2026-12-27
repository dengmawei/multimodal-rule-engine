package io.gewu.platform.plan;

import static io.gewu.platform.plan.PartitionPlanner.*;
import static io.gewu.platform.plan.PartitionPlannerTest.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;

class LogicalPartitionPlanTest {
  private static final Path RUNTIME = Path.of("../contract-json/src/test/resources/runtime/v2");
  private static final Path POINTS = Path.of("../build-verification/src/test/resources");
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity SPACE = id("plant-a");
  private static final Identity GROUP = id("G1");

  @Test void originalEightStageSamplingGraphKeepsBothPortsAndDerivesTheGroupExchange() throws Exception {
    var bytes = Files.readString(Path.of("../docs/sampling/compilation/frozen.json"));
    var stored = ExecutionPlanCodec.fromStored(new PackageDigest(
        "sha256:d0c9e8379dcc843d0aff39f4da30270532353755b4f63283822507289de820c5"), bytes);
    var graph = ExecutionPlanCodec.read(stored);
    var stages = new ArrayList<Stage>();
    for (var spec : graph.stages()) {
      var partition = spec.demands().partition();
      var value = partition.keyDomain().equals(id("asset")) ? id("P101") : GROUP;
      var caps = graph.nodes().stream().filter(n -> spec.nodeIds().contains(n.resolved().nodeId()))
          .flatMap(n -> n.resolved().requiredCapabilities().stream()).map(Identity::new).toList();
      stages.add(new Stage(spec.stageId(), partition, spec.demands().orderingProfile(), caps,
          List.of(new Budget(16_384, 0, caps)), null, List.of(new Member(value, 16_384, 0, null))));
    }

    var request = Request.forSampling(graph, null, 1, 1, stages);
    var plan = LogicalPartitionPlan.freeze(request, Strategy.STABLE);
    LogicalPartitionPlan.read(plan.digest(), plan.payload()).request().requireGraph(graph);
    assertEquals(8, request.stages().size());
    assertEquals(8, request.exchanges().size());
    var rekeys = request.exchanges().stream().filter(edge -> !edge.links().isEmpty()).toList();
    assertEquals(1, rekeys.size());
    assertEquals(List.of(new Link(id("P101"), GROUP)), rekeys.get(0).links());
    var source = new Partition(id("plant"), id("run"), id("v1"), rekeys.get(0).fromStage(), id("p0"));
    var steps = List.of(new Calculation(key("asset", "P101"), null, id("trigger"), List.of()));
    assertEquals(key("group", "G1"),
        plan.handoff(source, steps, 0, rekeys.get(0).toStage(), digest("pressure")).destinationKey());
    assertEquals(stored, ExecutionPlanCodec.freeze(graph));
    var missing = new Request(graph.planFingerprint(), null, 1, 1, stages, rekeys);
    assertThrows(IllegalArgumentException.class, () -> missing.requireGraph(graph));

    var understated = stages.stream().map(s -> new Stage(s.stageId(), s.partition(), s.orderingProfile(),
        s.requiredCapabilities(), s.budgets(), null, List.of(new Member(s.members().get(0).key(), 0, 0, null))))
        .toList();
    var failure = assertThrows(IllegalArgumentException.class,
        () -> Request.forSampling(graph, null, 1, 1, understated));
    assertEquals("PARTITION_STATE_UNDERESTIMATED", failure.getMessage());
    var undeclared = stages.stream().map(s -> new Stage(s.stageId(), s.partition(), s.orderingProfile(),
        List.of(), s.budgets(), null, s.members())).toList();
    failure = assertThrows(IllegalArgumentException.class,
        () -> Request.forSampling(graph, null, 1, 1, undeclared));
    assertEquals("PARTITION_CAPABILITY_UNDECLARED", failure.getMessage());
  }

  @Test void committedUpstreamVectorAndReplayPreserveTheOriginalTrigger() throws Exception {
    var frame = CODEC.read(Files.readString(RUNTIME.resolve("commit.json")), RuntimeCommit.class);
    var transfer = CODEC.read(Files.readString(RUNTIME.resolve("transfer.json")), Transfer.class);
    var source = stage("temperature", "unit", List.of(BUDGET), List.of(member("U01", 1)));
    var disabled = new Budget(0, 0, List.of());
    var target = stage("aggregate", "site", List.of(disabled, disabled, disabled, disabled, BUDGET),
        List.of(member("site-a", 1)));
    var edge = new Exchange(id("site-link"), source.stageId(), target.stageId(), digest("site-relation"),
        List.of(new Link(id("U01"), id("site-a"))));
    var request = new Request(digest("site-plan"), null, 1, 1, List.of(source, target), List.of(edge));
    var plan = LogicalPartitionPlan.freeze(request, Strategy.LOAD_AWARE);
    plan.requireFrame(frame);
    assertEquals(transfer.route(), plan.handoff(frame.predecessor().partition(), frame.calculations(), 0,
        target.stageId(), transfer.route().payloadDigest()));
    var unknown = CODEC.read(Files.readString(RUNTIME.resolve("lookup.json")), Lookup.class);
    assertThrows(IllegalStateException.class, () -> CODEC.transfer(frame, unknown, 0));
    var committed = new Lookup(2, CODEC.reference(frame), Outcome.COMMITTED);
    transfer.requireReplay(CODEC.transfer(frame, committed, 0));
  }

  @Test void pumpHandoffsUseCalculatedOrderEvenWhenBothStagesAreOnPartitionZero() throws Exception {
    var plan = LogicalPartitionPlan.freeze(pumps(1, null, 1, EDGE), Strategy.STABLE);
    var source = partition("read", id("p0"));
    var key = key("asset", "P101");
    var steps = List.of(new Calculation(key, null, id("trigger-1"), List.of()),
        new Calculation(key, null, id("trigger-2"), List.of()));
    var first = plan.handoff(source, steps, 0, id("mean"), digest("10"));
    var second = plan.handoff(source, steps, 1, id("mean"), digest("20"));
    assertEquals(key("group", "G1"), first.destinationKey());
    assertEquals(id("p0"), first.destinationPartition());

    var format = CODEC.read(Files.readString(RUNTIME.resolve("commit.json")), RuntimeCommit.class).stateFormat();
    var head = new Boundary(source, 0, 0, digest("initial"));
    var frame = new RuntimeCommit(2, head, 1, id("permit"), 1, List.of(), format, digest("state"),
        List.of(), steps, List.of(first, second));
    plan.requireFrame(frame);
    var proof = new Lookup(2, CODEC.reference(frame), Outcome.COMMITTED);
    var delivered = CODEC.transfer(frame, proof, 1);
    assertEquals(key, delivered.originalKey());
    assertEquals(id("trigger-2"), delivered.triggerId());
    assertEquals(second, delivered.route());

    var wrong = new Handoff(0, id("mean"), id("p1"), key("group", "G1"), first.payloadDigest());
    for (var bad : List.of(List.of(second, first), List.of(wrong, second))) {
      var invalid = new RuntimeCommit(2, head, 1, id("permit"), 1, List.of(), format, digest("state"),
          List.of(), steps, bad);
      assertThrows(IllegalArgumentException.class, () -> plan.requireFrame(invalid));
    }
    assertThrows(IllegalArgumentException.class,
        () -> plan.handoff(partition("read", id("p1")), steps, 0, id("mean"), digest("10")));
    assertThrows(IllegalArgumentException.class, () -> plan.handoff(source, steps, 0, id("read"), digest("10")));
    var waiting = new Calculation(key, id("incomplete"), null, List.of());
    assertThrows(IllegalArgumentException.class,
        () -> plan.handoff(source, List.of(waiting), 0, id("mean"), digest("10")));
  }

  private static Partition partition(String stage, Identity partitionId) {
    return new Partition(SPACE, id("replay"), id("v1"), id(stage), partitionId);
  }

  @Test void identicalAcceptedOrderPreservesEveryTemperatureAndResultIdentity() throws Exception {
    var ref = new SnapshotRef(SPACE, GROUP, new Revision("1"), RELATION);
    var snapshot = new AssetBindingSnapshotJsonCodec().read(
        Files.readString(POINTS.resolve("point-contracts/v1/snapshot-1.json")), ref,
        new ReadScope(SPACE, Set.of(GROUP)));
    var lines = Files.readAllLines(POINTS.resolve("group-temperature/v1/readings.jsonl")).subList(0, 4);
    var exchange = Exchange.toGroup(id("by-group"), id("read"), id("mean"), snapshot);
    assertEquals(EDGE, exchange);
    var expected = new ArrayList<Identity>();
    for (var count : List.of(1, 2, 4, 8)) {
      for (var strategy : Strategy.values()) {
        for (var preference : Preference.values()) {
          var plan = LogicalPartitionPlan.freeze(pumps(count, preference, count, exchange), strategy);
          var outputs = replay(plan, snapshot, lines);
          if (expected.isEmpty()) expected.addAll(outputs);
          assertEquals(expected, outputs);
        }
      }
    }
    assertEquals(3, Set.copyOf(expected).size());
  }

  /** 固定接管顺序，按实际目的分区和业务键持有独立状态。缺员时不产生输出。 */
  private List<Identity> replay(LogicalPartitionPlan plan, AssetBindingSnapshot snapshot, List<String> lines) {
    var stream = new DataStreamJsonCodec();
    var groups = new HashMap<Partition, PointGroup>();
    var means = new ArrayList<Double>();
    var outputs = new ArrayList<Identity>();
    for (int i = 0; i < lines.size(); i++) {
      var readings = stream.parse(snapshot.stream(), 1, 200 + i, lines.get(i));
      var update = readings.stream().map(snapshot::resolve).flatMap(Optional::stream).findFirst().orElseThrow();
      var key = new BusinessKey(id("asset"), update.assetId());
      var source = partition("read", plan.partition(id("read"), key));
      var step = new Calculation(key, id("sample-" + i), id("trigger-" + i), List.of());
      var route = plan.handoff(source, List.of(step), 0, id("mean"), digest(lines.get(i)));
      assertEquals(key("group", "G1"), route.destinationKey());
      var target = partition("mean", route.destinationPartition());
      var state = groups.computeIfAbsent(target, ignored -> new PointGroup(snapshot, 15_000));
      var actual = state.associate(update).finish();
      assertEquals(i + 1, actual.sequence());
      if (i == 0) {
        assertEquals(List.of(id("P102")), actual.missing());
        assertTrue(actual.mean().isEmpty());
        continue;
      }

      means.add(actual.mean().orElseThrow());
      var result = new Result(id("mean"), id("out"), step.triggerId(), new Revision("1"),
          update.reading().timestampMillis(), null, List.of());
      outputs.add(RuntimeIdentities.outputId(target, route.destinationKey(), result));
    }
    assertEquals(List.of(25.0, 30.0, 35.0), means);
    return outputs;
  }
}
