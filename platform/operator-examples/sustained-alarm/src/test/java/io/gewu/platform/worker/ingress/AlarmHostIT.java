package io.gewu.platform.worker.ingress;

import io.gewu.examples.alarm.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.platform.contracts.RuntimeWindow.*;
import static org.junit.jupiter.api.Assertions.*;

/** 原共享入口与真实受管宿主，内存日志。两包之间的图装配由测试解码器显式提供。 */
class AlarmHostIT extends ManagedTimeSamples {
  @TempDir Path root;

  @Test void exactPackagesInOrderedWorker() throws Exception {
    var conditions = Archives.read(Path.of("../condition-routing/target/packages/named-condition-1.0.0.zip"));
    var alarm = Archives.build();
    for (var file : List.of(Path.of("../condition-routing/target/packages/named-condition-1.0.0.zip"),
        Path.of("target/packages/sustained-alarm-1.0.0.zip"))) {
      var material = Archives.read(file);
      var validator = new StaticPackageValidator(ValidationProfile.defaults());
      var result = validator.validate(new PackageMaterial(material.manifest().packageId(),
              () -> Files.newInputStream(file), material.digest()),
          new ValidationContext(id(material.manifest().packageId()), root, () -> false));
      assertTrue(result.staticChecksPassed(), () -> result.diagnostics().toString());
      assertNotNull(result.inventory());
    }
    var upstream = conditions.resolve(root, Samples.snapshot(),
        conditions.manifest().annotations().get("gewu:example"), Samples.CONDITIONS);
    var contract = upstream.outputContracts().get("out");
    var plan = alarm.resolve(root, contract, Samples.example(), Samples.STRICT);
    var live = alarm.resolve(root, contract, Samples.example().replace("STRICT", "TIMELY"), Samples.TIMELY);
    String conditionJson = conditions.manifest().annotations().get("gewu:example");
    new AlarmAdmission().verify(upstream, conditionJson, plan, Samples.example(), true);
    new AlarmAdmission().verify(upstream, conditionJson, live, Samples.example().replace("STRICT", "TIMELY"), false);

    try (var first = conditions.load(root); var second = alarm.load(root)) {
      var evaluator = conditions.factory(first).create(upstream, null);
      evaluator.open();
      try {
        var factory = alarm.factory(second);
        var replay = run(evaluator, factory, plan, contract, Policy.STRICT);
        assertEquals(replay, run(evaluator, factory, plan, contract, Policy.STRICT));
        var timely = run(evaluator, factory, live, contract, Policy.TIMELY);
        assertEquals(times(replay), times(timely));
        jump(evaluator, factory, plan, contract);
      } finally {
        evaluator.close();
      }
    }
  }

  private static ManagedTimeHost host(Operator evaluator, OperatorFactory factory,
                                      ResolvedNode plan, EventContract contract, Route route) {
    var binding = new Binding(plan, factory, Map.of(), Map.of("in", contract), frame -> {
      var value = decode(frame).get(0).event().value();
      var at = value.eventTime().epochSeconds();
      int temperature = number(value);
      // 原入口夹具仅收整数。本样本用 -999 传递明确缺测，进条件包前恢复为 null。
      var reading = Samples.reading(A.value(), at, temperature == -999 ? null : temperature,
          frame.reading().report().position().position() + 1, at + 120, "D1.D2");
      return List.of(Samples.evaluate(evaluator, reading));
    }, action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));
    return new ManagedTimeHost(PARTITION, LIMITS, plan.requiredCapabilities(), List.of(binding), List.of(route));
  }

  private static List<Long> times(List<OutputRecord> records) {
    return records.stream().map(r -> r.eventTime().epochSeconds()).toList();
  }

  private List<OutputRecord> run(Operator evaluator, OperatorFactory factory,
                                 ResolvedNode plan, EventContract contract, Policy policy) throws Exception {
    var route = route(A, A, Mode.ORDERED, policy, plan.nodeId());
    var events = new ArrayList<OutputRecord>();
    var fixture = JsonMapper.builder().build().readTree(Files.readString(Samples.SOURCE));
    try (var source = new Source(route)) {
      Snapshot state = null;
      for (var sample : fixture.get("actions")) {
        // 每步更换宿主，从上次候选继续。不依赖算子实例或当前墙钟。
        try (var worker = host(evaluator, factory, plan, contract, route)) {
          if (state == null) state = worker.empty();
          long at = sample.get("at").longValue() * 1000;
          if (!sample.has("action")) {
            var temp = sample.get("fields").get("temperature");
            var buffered = worker.apply(state, source.sample(A, at, at, temp.isNull() ? -999 : temp.intValue()));
            assertEquals(Decision.BUFFERED, buffered.decision());
            state = buffered.state();
            at++;
          }
          var result = worker.apply(state, policy == Policy.STRICT ? source.progress(at) : source.cutoff(A, at));
          state = result.state();
          result.outputs().forEach(e -> events.add(e.value()));
          var frame = state.branches().get(A).frames().get(plan.nodeId());
          var status = ((ObjectValue) frame.states().values().iterator().next()).values();
          assertEquals(new BooleanValue(at >= 110000 && at < 200000), status.get("active"));
        }
      }
    }
    assertEquals(List.of(110L, 200L), times(events));
    var first = events.get(0).payload().values();
    var second = events.get(1).payload().values();
    assertEquals(new TextValue("TRIGGERED"), first.get("transition"));
    assertEquals(new TextValue("RECOVERED"), second.get("transition"));
    assertEquals(first.get("episodeId"), second.get("episodeId"));
    assertNotEquals(first.get("eventId"), second.get("eventId"));
    return events;
  }

  private void jump(Operator evaluator, OperatorFactory factory, ResolvedNode plan, EventContract contract) {
    var route = route(A, A, Mode.ORDERED, Policy.STRICT, plan.nodeId());
    try (var source = new Source(route); var worker = host(evaluator, factory, plan, contract, route)) {
      var state = worker.apply(worker.empty(), source.sample(A, 0, 0, 90)).state();
      state = worker.apply(state, source.progress(40000)).state();
      state = worker.apply(state, source.sample(A, 50000, 50000, 79)).state();
      var result = worker.apply(state, source.progress(90000));
      assertTrue(result.outputs().isEmpty());
      assertEquals(Decision.LATE, worker.apply(result.state(), source.sample(A, 91000, 40000, 91)).decision());
    }
  }
}
