package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.plan.SamplingTrial.*;
import static io.gewu.platform.workbench.graph.application.SamplingTrials.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;

class SamplingTrialsTest {
  static final String BEARER = "Bearer " + "a".repeat(32);

  static Request request(ExecutionPlan plan, ExecutionPlan second, int limit) {
    var base = new Version("1", plan.planFingerprint().value());
    var other = second == null ? null : new Version("2", second.planFingerprint().value());
    var rows = List.of(
        new Row("source", "P101", 0, Map.of("inlet", .50, "outlet", 1.20)),
        new Row("source", "P101", 1000, Map.of("$test", .55)),
        new Row("source", "P101", 3000, Map.of("outlet", 1.35)),
        new Row("source", "P101", 4000, Map.of("$test", .60)),
        new Row("source", "P101", 6000, Map.of("$test", .60)),
        new Row("source", "P101", 8000, Map.of("inlet", .65, "outlet", 1.50)));
    return new Request(base, other, null, 0, 10000, limit, rows,
        List.of(new SimulatedPoint("test", "source", "P101", "inlet")), null,
        List.of(expect("http", .65, .80, .75, .75, .85), expect("change", .65, .80, .75, .85),
            expect("period", .75, .85), expect("point", .65, .80, .75, .75, .85)));
  }

  static Expectation expect(String node, Double... values) {
    return new Expectation(node, "P101", "result", "value", values.length, List.of(values));
  }

  static SamplingTrials service(Gateway gateway, MultiRoleSnapshot snapshot, ExecutionPlan... plans) {
    return serviceForGraph(gateway, snapshot, "pressure", plans);
  }

  static SamplingTrials serviceForGraph(Gateway gateway, MultiRoleSnapshot snapshot,
                                         String graph, ExecutionPlan... plans) {
    var actor = new GraphActor("tenant", "org", "plant", "user", "service", Long.MAX_VALUE, false);
    var permissions = mock(HttpPackageGraphClient.class);
    when(permissions.authorizeDebug(BEARER, "plant", true)).thenReturn(actor);
    var preparation = mock(GraphRunPreparation.class);
    var workbench = mock(GraphWorkbenchService.class);
    for (int i = 0; i < plans.length; i++) {
      var revision = new Revision(Integer.toString(i + 1));
      var plan = plans[i];
      when(preparation.forDebug(actor, graph, revision, plan.planFingerprint())).thenReturn(
          new GraphRunPreparation.Prepared("tenant", "org", "plant", graph, revision, plan, List.of()));
      when(workbench.recheckResources(BEARER, actor, graph, revision, plan)).thenReturn(
          new GraphPointBindings.Result(Map.of(), Map.of(), Map.of(), Map.of(snapshot.ref().contentDigest(), snapshot)));
    }
    return new SamplingTrials(permissions, preparation, workbench, gateway, Clock.systemUTC());
  }

  @Test void rejectsAssetRoleClockAndWindowBeforeAnyExecution() throws Exception {
    var compiler = new SamplingCompilationTest();
    var plan = compiler.trialPlan(Map.of(), false, false);
    var gateway = mock(Gateway.class);
    var trials = service(gateway, compiler.trialSnapshot(), plan);
    var valid = request(plan, null, 100);
    for (var row : List.of(new Row("source", "P102", 0, Map.of("inlet", 1d)),
        new Row("source", "P101", 0, Map.of("other", 1d)),
        new Row("source", "P101", 0, Map.of("$unknown", 1d)),
        new Row("calc", "P101", 0, Map.of("inlet", 1d)))) {
      var invalid = new Request(valid.base(), null, null, 0, 1000, 10, List.of(row), List.of(), null, List.of());
      assertThrows(IllegalArgumentException.class, () -> trials.run(BEARER, "plant", "pressure", invalid));
    }
    var longComparison = new Request(valid.base(), new Version("2", plan.planFingerprint().value()),
        null, 0, 15001, 50, valid.rows(), valid.simulatedPoints(), null, valid.expectations());
    assertThrows(IllegalArgumentException.class, () -> trials.run(BEARER, "plant", "pressure", longComparison));
    var reverse = new ArrayList<>(valid.rows());
    Collections.reverse(reverse);
    assertThrows(IllegalArgumentException.class, () -> new Fixture(0, 10000, reverse, 100));
    assertThrows(IllegalArgumentException.class, () -> scope(plan, "missing"));
    verifyNoInteractions(gateway);
  }

  @Test void authorizedPreviewUsesFrozenStreamOnceAndShortReadCannotPass() throws Exception {
    var compiler = new SamplingCompilationTest();
    var plan = compiler.trialPlan(Map.of(), false, false);
    var gateway = mock(Gateway.class);
    var snapshot = compiler.trialSnapshot();
    var trials = service(gateway, snapshot, plan, plan);
    var stream = snapshot.content().streams().iterator().next();
    var query = new Preview("source", "P101", "inlet", "pumps", 0, "7", 2);
    var streamJson = GraphDocuments.read(new DataStreamJsonCodec().writeStream(stream));
    var raw = """
        {"deviceId":"device","timestamp":1000,"properties":{"inlet":0.5,"outlet":1.2}}
        """;
    var sample = GraphDocuments.read("""
        {"partition":0,"position":"7","pointer":null,"rawJson":%s}
        """.formatted(GraphDocuments.write(raw)));
    when(gateway.sample(BEARER, stream, query)).thenReturn(
        GraphDocuments.read(GraphDocuments.write(Map.of("stream", streamJson, "samples", List.of(sample)))));
    when(gateway.execute(any())).thenAnswer(call -> {
      var command = call.getArgument(0, Command.class);
      assertEquals(List.of(new Row("source", "P101", 1000, Map.of("inlet", .5, "outlet", 1.2))),
          command.fixture().rows());
      return new Evidence(command.runScope(), plan.planFingerprint().value(), command.fixture().digest(),
          "source", List.of("source"), 1, 2, false, List.of(
              new Observation(0, 1000, "source", "P101", "inlet", "EMITTED", "{\"inlet\":0.5}"),
              new Observation(0, 1000, "source", "P101", "outlet", "EMITTED", "{\"outlet\":1.2}")));
    });
    var valid = request(plan, plan, 100);
    var request = new Request(valid.base(), valid.candidate(), "source", 0, 2000, 100, List.of(), List.of(), query,
        List.of(new Expectation("source", "P101", "inlet", "inlet", 1, List.of(.5))));
    var report = trials.run(BEARER, "plant", "pressure", request);
    assertEquals("INCONCLUSIVE", report.base().status());
    assertEquals("INCONCLUSIVE", report.comparison());
    verify(gateway).sample(BEARER, stream, query);
    verify(gateway, times(2)).execute(any());
  }

  @Test void missingEvidenceNeverProvesZeroOrMatchingCount() throws Exception {
    var compiler = new SamplingCompilationTest();
    var plan = compiler.trialPlan(Map.of(), false, false);
    var version = request(plan, null, 50).base();
    var input = new Row("source", "P101", 1000, Map.of("inlet", .5, "outlet", 1.2));
    var fixture = new Fixture(0, 2000, List.of(input), 50);
    var command = new Command("plant", "isolated", ExecutionPlanCodec.freeze(plan), "source", fixture);
    var nodes = Map.of("source", scope(plan, "source").get(0));
    var rows = List.of(new Observation(0, 1000, "source", "P101", "inlet", "EMITTED", "{\"inlet\":0.5}"));
    var expected = List.of(new Expectation("source", "P101", "inlet", "inlet", 1, List.of(.5)),
        new Expectation("source", "P101", "outlet", "outlet", 0, List.of()));
    var missing = new Evidence("isolated", version.planFingerprint(), fixture.digest(), "source",
        List.of("source"), 1, 1, false, rows);
    var report = TrialAssertions.evaluate(version, command, nodes, missing, expected, true);
    assertEquals("INCONCLUSIVE", report.status());
    assertTrue(report.assertions().stream().allMatch(a -> a.status().equals("INCONCLUSIVE")));
    var wrongScope = new Evidence("other", version.planFingerprint(), fixture.digest(), "source",
        List.of("source"), 1, 1, false, rows);
    assertThrows(GraphException.class, () ->
        TrialAssertions.evaluate(version, command, nodes, wrongScope, expected, true));
  }
}
