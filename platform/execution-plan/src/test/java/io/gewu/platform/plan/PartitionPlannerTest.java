package io.gewu.platform.plan;

import static io.gewu.platform.plan.PartitionPlanner.*;
import static io.gewu.platform.plan.PartitionPlanner.Strategy.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PartitionPlannerTest {
  static final Identity KEYED = id("KEYED_STATE_V1");
  static final Budget BUDGET = new Budget(4096, 64, List.of(KEYED));
  static final PackageDigest GRAPH = digest("pump-mean");
  static final PackageDigest RELATION = new PackageDigest(
      "sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d");
  static final Exchange EDGE = new Exchange(id("by-group"), id("read"), id("mean"), RELATION,
      List.of(new Link(id("P101"), id("G1")), new Link(id("P102"), id("G1"))));

  static Identity id(String value) { return new Identity(value); }
  static PackageDigest digest(String value) { return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)); }
  static BusinessKey key(String domain, String value) { return new BusinessKey(id(domain), id(value)); }

  static Member member(String name, int rate) {
    return new Member(id(name), 32, 1, new Load(rate, 1, 0, 0));
  }

  static Stage stage(String name, String domain, List<Budget> budgets, List<Member> members) {
    var semantics = new EventContract.KeySemantics(domain, List.of("entityKey"), id("text"));
    return new Stage(id(name), new NodeRequirements.Partition(id(domain), semantics),
        id("key-order"), List.of(KEYED), budgets,
        members.get(0).load() == null ? null : digest("measurement-" + name), members);
  }

  static Request pumps(int count, Preference preference, int concurrency, Exchange edge) {
    var budgets = Collections.nCopies(count, BUDGET);
    return new Request(GRAPH, preference, concurrency, concurrency + 1,
        List.of(stage("read", "asset", budgets, List.of(member("P102", 1), member("P101", 3))),
            stage("mean", "group", budgets, List.of(member("G1", 4)))), List.of(edge));
  }

  private Request single(List<Budget> budgets, List<Member> members) {
    return new Request(GRAPH, null, 1, 1, List.of(stage("read", "asset", budgets, members)), List.of());
  }

  @Test void stableFallbackIsIndependentOfEnumerationAndRejectsUnfrozenKeys() {
    var a = new Member(id("A"), 12, 0, null);
    var b = new Member(id("B"), 12, 0, null);
    var budgets = Collections.nCopies(8, BUDGET);
    var request = single(budgets, List.of(a, b));
    assertEquals(Preference.BALANCED, request.preference());
    assertEquals(1, compare(request).size());
    assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.freeze(request, LOAD_AWARE));
    var plan = LogicalPartitionPlan.freeze(request, STABLE);
    assertEquals(plan.digest(), LogicalPartitionPlan.freeze(single(budgets, List.of(b, a)), STABLE).digest());
    assertEquals(plan.partition(id("read"), key("asset", "A")),
        LogicalPartitionPlan.freeze(single(budgets, List.of(a)), STABLE).partition(id("read"), key("asset", "A")));
    assertThrows(IllegalArgumentException.class, () -> plan.partition(id("read"), key("asset", "NEW")));
    assertThrows(IllegalArgumentException.class, () -> plan.partition(id("read"), key("group", "A")));
    assertThrows(IllegalArgumentException.class, () -> single(budgets, List.of(a, a)));
    assertThrows(IllegalArgumentException.class, () -> single(budgets, List.of(a, member("B", 1))));
  }

  @Test void heavyKeysAreAssignedWholeWithDeterministicTies() {
    for (int scenario = 0; scenario < 3; scenario++) {
      var members = new ArrayList<Member>();
      for (int i = 0; i < 100; i++) {
        int rate = switch (scenario) {
          case 0 -> 50;
          case 1 -> i % 8 == 0 && i <= 56 ? 395 : 20;
          default -> i == 0 ? 2030 : 30;
        };
        members.add(member("G" + (100 + i), rate));
      }
      var budgets = Collections.nCopies(8, BUDGET);
      var plans = compare(single(budgets, members));
      Collections.reverse(members);
      assertEquals(plans, compare(single(budgets, members)));
      var actual = plans.get(1).layouts().get(0);
      assertEquals(100, actual.assignments().stream().map(Assignment::key).distinct().count());
      assertEquals(100, actual.assignments().size());
      assertEquals(0, actual.assignments().get(0).partition());
      assertEquals(5000, actual.usage().stream().mapToLong(Usage::nanosPerSecond).sum());
      assertEquals(List.of(650L, 635L, 2030L).get(scenario),
          actual.usage().stream().mapToLong(Usage::nanosPerSecond).max().orElseThrow());
    }
  }

  @Test void capabilitiesStateTimersAndFanOutConstrainPlacement() {
    var slow = new Member(id("B"), 10, 1, new Load(2, 3, 4, 2));
    var budgets = List.of(new Budget(100, 10, List.of()), new Budget(9, 10, List.of(KEYED)),
        new Budget(100, 0, List.of(KEYED)), new Budget(100, 1, List.of(KEYED)), BUDGET);
    var result = compare(single(budgets, List.of(member("A", 20), slow))).get(1).layouts().get(0);
    assertEquals(List.of(new Assignment(id("A"), 4), new Assignment(id("B"), 3)), result.assignments());
    assertEquals(new Usage(10, 1, 22), result.usage().get(3));

    var failures = List.of("PARTITION_CAPABILITY_MISSING", "PARTITION_STATE_LIMIT", "PARTITION_TIMER_LIMIT");
    for (int i = 0; i < failures.size(); i++) {
      var request = single(List.of(budgets.get(i)), List.of(slow));
      assertEquals(failures.get(i), compare(request).get(0).conflict().reason());
      assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.freeze(request, LOAD_AWARE));
    }
    assertThrows(ArithmeticException.class, () -> new Load(Long.MAX_VALUE, 2, 1, 1).nanosPerSecond());
  }

  @Test void changingKeyRequiresCompleteUnambiguousFrozenRelation() {
    for (var links : List.of(List.<Link>of(), List.of(EDGE.links().get(0)),
        List.of(EDGE.links().get(0), EDGE.links().get(0)),
        List.of(EDGE.links().get(0), new Link(id("P102"), id("G2"))))) {
      var edge = new Exchange(EDGE.exchangeId(), EDGE.fromStage(), EDGE.toStage(), RELATION, links);
      assertThrows(IllegalArgumentException.class, () -> pumps(1, null, 1, edge));
    }
    var original = pumps(2, null, 1, EDGE);
    assertThrows(IllegalArgumentException.class,
        () -> new Request(GRAPH, null, 1, 1, original.stages(), List.of(EDGE, EDGE)));
    assertThrows(IllegalArgumentException.class, () -> pumps(1, null, 1,
        new Exchange(EDGE.exchangeId(), EDGE.fromStage(), EDGE.toStage(), null, EDGE.links())));
  }

  @Test void constrainedCandidateCanAvoidAStableCollisionWithoutDroppingTheColdKey() {
    var members = List.of(member("A", 20), member("B", 10));
    var test = single(List.of(BUDGET, BUDGET), members);
    int index = compare(test).get(0).layouts().get(0).assignments().get(0).partition();
    var budgets = new ArrayList<>(List.of(BUDGET, BUDGET));
    budgets.set(index, new Budget(0, 0, List.of()));
    var request = single(budgets, members);
    assertEquals("PARTITION_CAPABILITY_MISSING", compare(request).get(0).conflict().reason());
    var candidate = LogicalPartitionPlan.freeze(request, LOAD_AWARE);
    assertEquals(List.of(new Assignment(id("A"), 1 - index), new Assignment(id("B"), 1 - index)),
        candidate.selected().layouts().get(0).assignments());
  }

  @Test void crossStageForwardKeepsTheKeyAndRefusesAnImplicitAlias() {
    var members = List.of(member("A", 20));
    var stages = List.of(stage("one", "asset", List.of(BUDGET), members),
        stage("two", "asset", List.of(BUDGET), members));
    var forward = new Exchange(id("edge"), id("one"), id("two"), null, List.of());
    var request = new Request(GRAPH, null, 1, 1, stages, List.of(forward));
    var plan = LogicalPartitionPlan.freeze(request, STABLE);
    var key = key("asset", "A");
    var source = new RuntimeCommit.Partition(id("plant"), id("run"), id("v1"), id("one"), id("p0"));
    var steps = List.of(new RuntimeCommit.Calculation(key, null, id("trigger"), List.of()));
    assertEquals(key, plan.handoff(source, steps, 0, id("two"), digest("data")).destinationKey());
    var invalid = new Exchange(id("edge"), id("one"), id("two"), RELATION, List.of(new Link(id("A"), id("B"))));
    assertThrows(IllegalArgumentException.class, () -> new Request(GRAPH, null, 1, 1, stages, List.of(invalid)));
  }

  @Test void snapshotAndResourceConflictAreReproducible() throws Exception {
    var request = pumps(2, null, 2, EDGE);
    var plan = LogicalPartitionPlan.freeze(request, LOAD_AWARE);
    var constrained = single(List.of(new Budget(64, 1, List.of(KEYED))),
        List.of(member("P101", 3), member("P102", 1)));
    var rejected = compare(constrained);
    assertEquals(new Conflict(id("read"), id("P102"), "PARTITION_TIMER_LIMIT"), rejected.get(0).conflict());
    assertEquals("NO_FEASIBLE_PARTITION", rejected.get(1).conflict().reason());
    assertTrue(rejected.stream().allMatch(result -> result.layouts().isEmpty()));
    assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.freeze(constrained, STABLE));

    var json = JsonMapper.builder().build();
    var samples = Path.of("src/test/resources/partition-planning/v1");
    var conflict = json.readTree(Files.readString(samples.resolve("conflict.json")));
    assertEquals(constrained, json.treeToValue(conflict.get("request"), Request.class));
    assertEquals(json.valueToTree(rejected), conflict.get("candidates"));
    assertEquals(Files.readString(samples.resolve("snapshot.json")), plan.payload());
    assertEquals(plan.digest(), LogicalPartitionPlan.read(plan.digest(), plan.payload()).digest());
    var edited = plan.payload().replace("\"partition\":0", "\"partition\":1");
    assertNotEquals(plan.payload(), edited);
    assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.read(plan.digest(), edited));
    assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.read(digest(edited), edited));
    var unknown = plan.payload().replace("logical-partitions-v1", "logical-partitions-v2");
    assertThrows(IllegalArgumentException.class, () -> LogicalPartitionPlan.read(digest(unknown), unknown));
  }
}
