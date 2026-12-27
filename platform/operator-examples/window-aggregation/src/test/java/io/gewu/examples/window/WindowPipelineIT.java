package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.WindowIngress;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.window.Packages.*;
import static io.gewu.examples.window.Replay.*;
import static io.gewu.examples.window.WindowSpec.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 真实分支时间线和宿主处理采集侧。成员结果在测试中显式交给组键 SDK，未代替正式阶段交接。 */
class WindowPipelineIT {
  @TempDir Path root;
  private static final JsonMapper JSON = new JsonMapper();
  private static final Identity POINT = id("temperature");
  private static final DataStreamContract.StreamRef REF = new DataStreamContract.StreamRef(
      id("space"), id("source"), POINT, new Revision("1"), new Revision("2"));
  private static final DataStreamContract STREAM = new DataStreamContract(1, REF, List.of(
      new DataStreamContract.PointField("properties.temperature", POINT, ValueType.Primitive.INT32, "℃")));
  private static final Limits LIMITS = new Limits(2, 64, 500000, 120000, 64, 100, 100);

  @Test void exactPackagesAtWorker() throws Exception {
    var stats = archive(false);
    var association = archive(true);
    var validator = new StaticPackageValidator(ValidationProfile.defaults());
    for (var pkg : List.of(stats, association)) {
      var name = pkg.manifest().packageId();
      var path = Path.of("target/packages", name + "-1.0.0.zip");
      var validation = validator.validate(new PackageMaterial(name, () -> Files.newInputStream(path), pkg.digest()),
          new ValidationContext(id(name), root, () -> false));
      assertTrue(validation.staticChecksPassed(), () -> validation.diagnostics().toString());
      assertNotNull(validation.inventory());
      System.out.println(name + " " + pkg.digest().value() + " STATIC_OK");
    }

    try (var a = stats.load(root); var b = association.load(root)) {
      for (var policy : Policy.values()) {
        for (String method : List.of("HELD", "SAMPLES")) {
          var node = ArchiveTest.plan(root, stats, null, policy.name(), method, false);
          var group = ArchiveTest.plan(root, association, node.outputContracts().get("out"), policy.name(), method, false);
          WindowAdmission.verify(node, group, REL, policy, method);
          for (String source : List.of("local", "external")) {
            for (String name : List.of("unit-temperature-on-time", "unit-temperature-late-reading"))
              replay(node, stats.factory(a), group, association.factory(b), name, source);
          }
        }
      }
    }
  }

  private void replay(ResolvedNode node, OperatorFactory stats, ResolvedNode group, OperatorFactory association,
                      String name, String source) throws Exception {
    var sample = JSON.readTree(Files.readString(DATA.resolve(name + ".json")));
    var asset = JSON.readTree(Files.readString(DATA.resolve("assets.json"))).get("sources").get(source);
    var spec = read(node.canonicalConfig(), false);
    boolean strict = spec.policy() == Policy.STRICT;
    String branch = strict ? "complete" : "timely";
    String method = spec.held() ? "held" : "samples";
    int partition = asset.get("partition").asInt();
    var expected = Files.readAllLines(EXPECTED.resolve(name + ".csv")).stream().map(line -> line.split(",", -1))
        .filter(r -> r[4].equals(method) && r[5].equals(branch + "-10") && r[12].equals("FINAL"))
        .collect(Collectors.toMap(r -> r[3], r -> r));
    assertEquals(3, expected.size());
    var routes = new ArrayList<Route>();
    for (var entry : asset.get("bindings").properties()) {
      var key = entry.getValue().asString();
      if (!Set.of("P101", "P102").contains(key)) continue;
      var lane = new IngressBranch.Lane(partition, id(entry.getKey()));
      var input = new IngressBranch(REF, id(branch + "-" + key), id(key), spec.policy(),
          strict ? ProgressSource.VERIFIED_MARKER : ProgressSource.NONE, 0, sample.at("/params/ttl").asLong() * 1000,
          List.of(new IngressBranch.Input(lane, List.of(POINT))));
      routes.add(new Route(input, Mode.ORDERED, List.of(node.nodeId()), t -> { throw new AssertionError(); }));
    }

    var ingress = new WindowIngress(STREAM, partition, routes.stream().map(Route::branch).toList());
    var ids = new HashMap<Long, String>();
    var binding = new Binding(node, stats, Map.of(), Map.of("in", WindowPlan.readings(spec)), frame -> {
      var reading = frame.reading();
      long offset = reading.report().position().position();
      var row = new DataStreamJsonCodec().parse(STREAM, partition, offset,
          new String(PartitionUpdate.decode(frame.source()), UTF_8)).get(0);
      String sampleId = ids.get(offset);
      var value = Replay.reading(frame.subject().value(), sampleId, row.timestampMillis(),
          ((Int32Value) row.value()).value(), spec.held() ? reading.expiresAtMillis() : null);
      return List.of(new InputEvent("in", new EventRecord(id(sampleId), value, Map.of())));
    }, action -> Phase.CLOSE_INTERVAL, diagnostic -> fail(diagnostic.message()));

    var unit = new Replay(group, association, REL, "U01");
    long receivedAt = -1;
    try (var host = new ManagedTimeHost(PART, LIMITS, CAPS, List.of(binding), routes);
         var restart = new ManagedTimeHost(PART, LIMITS, CAPS, List.of(binding), routes)) {
      var state = host.empty();
      int late = 0;
      for (var action : sample.get("actions")) {
        long at = action.get("at").asLong() * 1000;
        if (action.has("sample")) {
          var origin = action.get(source);
          long offset = origin.get(1).asLong();
          ids.put(offset, action.get("id").asString());
          String raw = """
              {"deviceId":"%s","timestamp":%d,"properties":{"temperature":%d}}
              """.formatted(origin.get(0).asString(), action.get("sample").asLong() * 1000,
              action.at("/fields/temperature").asInt());
          var result = host.apply(state, ingress.sample(at, offset, raw));
          assertTrue(result.outputs().isEmpty());
          if (result.decision() == Decision.LATE) late++;
          else assertEquals(Decision.BUFFERED, result.decision());
          state = result.state();
          continue;
        }
        if (!action.has("branch") || !action.get("branch").asString().equals(branch)) {
          if (strict && at < Long.parseLong(expected.get("U01")[2]) * 1000) assertTrue(unit.results.isEmpty());
          continue;
        }

        for (var route : routes) {
          long boundary = action.get(strict ? "through" : "end").asLong() * 1000;
          var event = ingress.close(route.branch(), at, boundary);
          var result = host.apply(state, event);
          assertEquals(result, restart.apply(state, event));
          state = result.state();
          assertEquals(1, result.outputs().size());
          var value = result.outputs().get(0).value();
          String key = route.branch().subject().value();
          verify(value, expected.get(key), at);
          var row = value.payload();
          var evidence = spec.held() ? list(row, "segments").stream().map(ObjectValue.class::cast)
              .map(s -> str(s, "id") + "@" + num(s, "from") / 1000 + "-" + num(s, "to") / 1000)
              .collect(Collectors.joining("+")) : "n=" + num(row, "count");
          assertEquals(expected.get(key)[13], evidence);
          assertEquals(spec.held() ? 10000 : num(row, "count"), num(row, "denominator"));
          assertTrue(unit.results.isEmpty());
          unit.send(value);
          receivedAt = at;
          unit.recover();
          unit.send(value);
        }
      }
      assertEquals(!strict && name.endsWith("late-reading") ? 1 : 0, late);
      assertEquals(1, unit.results.size());
      var output = unit.results.get(0);
      verify(output, expected.get("U01"), receivedAt);
      assertEquals(2, num(output.payload(), "participating"));
      assertEquals(2, list(output.payload(), "members").size());
      System.out.printf("%s %s %s %s %s %s U01=%s late=%d%n", name, source, method, branch,
          expected.get("P101")[13], expected.get("P102")[13], expected.get("U01")[10], late);

      // 另加邻窗边界，不改变上游样本。已发布前沿恰为第 10 秒，接替应进入第二窗。
      var first = routes.stream().filter(r -> r.branch().subject().equals(id("P101"))).findFirst().orElseThrow();
      String raw = """
          {"deviceId":"%s","timestamp":10000,"properties":{"temperature":50}}
          """.formatted(first.branch().inputs().get(0).lane().device().value());
      long offset = Collections.max(ids.keySet()) + 1;
      ids.put(offset, "replacement");
      var next = restart.apply(state, ingress.sample(14000, offset, raw));
      assertEquals(Decision.BUFFERED, next.decision());
      state = next.state();
      for (var route : routes) {
        var event = ingress.close(route.branch(), 20000, 20000);
        var result = restart.apply(state, event);
        assertEquals(result, host.apply(state, event));
        state = result.state();
        assertEquals(1, result.outputs().size());
        var value = result.outputs().get(0).value();
        assertEquals(10000, num(value.payload(), "start"));
        boolean replaced = route.equals(first);
        assertMean(value, replaced ? "50" : null);
        assertEquals(replaced ? 1 : 0, num(value.payload(), "count"));
        if (spec.held()) assertEquals(replaced ? 10000 : 5000, num(value.payload(), "coveredMillis"));
        unit.send(value);
      }
      assertEquals(2, unit.results.size());
      assertMean(unit.results.get(1), null);
      assertEquals(1, num(unit.results.get(1).payload(), "participating"));
      assertNotEquals(str(output.payload(), "resultId"), str(unit.results.get(1).payload(), "resultId"));
    }
    unit.operator.close();
  }

  private static void verify(OutputRecord value, String[] row, long at) {
    assertEquals(Long.parseLong(row[2]) * 1000, at);
    assertEquals(row[3], str(value.payload(), "object"));
    assertEquals(Long.parseLong(row[6]), num(value.payload(), "revision"));
    assertEquals(Long.parseLong(row[7]) * 1000, num(value.payload(), "start"));
    assertEquals(Long.parseLong(row[8]) * 1000, num(value.payload(), "asOf"));
    assertEquals(row[12], str(value.payload(), "stage"));
    assertMean(value, row[10]);
  }
}
