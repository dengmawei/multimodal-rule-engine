package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.fields.Samples.*;
import static io.gewu.examples.fields.ArchiveTest.example;
import static org.junit.jupiter.api.Assertions.*;

class FieldPipelineIT extends FieldPipelineFixture {
  @Test void pressureAndRestoredState() throws Exception {
    var source = load("source", "asset-input", example("asset-input"), new InputContracts(Map.of()));
    var joinEdges = edges(source.node(), PRESSURE);
    var join = load("join", "same-asset", example("same-asset"), joinEdges);
    var calc = load("calc", "field-arithmetic", example("field-arithmetic"), edges(join.node(), Map.of("input", "row")));
    var contract = calc.node().outputContracts().get("row");
    assertEquals("MPa", contract.fields().get("dp").unit());
    assertEquals("MPa", contract.fields().get("mid").unit());
    assertEquals("1", contract.fields().get("ratio").unit());
    assertEquals(join.node().outputContracts().get("row").fields().get("outlet"), contract.fields().get("outlet"));
    var runner = join.runner();
    var arithmetic = calc.runner();
    var states = new HashMap<TextValue, SamplingGroupRunner.Snapshot>();
    class Replay {
      long offset;
      OutputRecord apply(String pump, long time, Map<String, Double> values, Double expected) {
        var group = sample(snapshot, pump, ++offset, time, values);
        var inputs = source.source(group);
        var previous = Optional.ofNullable(states.get(group.businessKey()));
        if (inputs.size() == 2)
          assertThrows(IllegalArgumentException.class,
              () -> runner.invoke(group.sampling(), List.of(inputs.get(0)), CLOCK, previous));
        var candidate = runner.invoke(group.sampling(), inputs, CLOCK, previous);
        states.put(group.businessKey(), candidate.state());
        assertEquals(expected == null ? 0 : 1, candidate.outputs().size());
        if (expected == null) return null;
        var result = calculate(arithmetic, group, candidate.outputs().get(0).value());
        assertEquals(new Float64Value(expected), result.payload().field("dp").value());
        return result;
      }
    }
    var replay = new Replay();
    var initial = replay.apply("P101", 0, Map.of("inlet", .5, "outlet", 1.2), .70);
    assertEquals(new Float64Value(.85), initial.payload().field("mid").value());
    replay.apply("P102", 0, Map.of("outlet", 1.1), null);
    replay.apply("P101", 1000, Map.of("inlet", .55), .65);
    replay.apply("P102", 1000, Map.of("inlet", .2), .90);
    replay.apply("P102", 2000, Map.of("outlet", 1.15), .95);
    replay.apply("P101", 3000, Map.of("outlet", 1.35), .80);
    replay.apply("P101", 4000, Map.of("inlet", .6), .75);
    replay.apply("P101", 6000, Map.of("inlet", .6), .75);
    var before = states.get(new TextValue("P101"));
    replay.apply("P101", 8000, Map.of("inlet", .65, "outlet", 1.5), .85);
    states.put(new TextValue("P101"), before);
    replay.apply("P101", 8000, Map.of("outlet", 1.5), .90);
    replay.apply("P101", 8000, Map.of("inlet", .65), .85);
    var zero = replay.apply("P101", 9000, Map.of("inlet", 0d), 1.50);
    assertEquals(NullValue.INSTANCE, zero.payload().field("ratio").value());
    assertEquals(new Float64Value(.75), zero.payload().field("mid").value());
    assertEquals(new ListValue(List.of(new TextValue("ratio/DIVIDE_BY_ZERO"))), zero.payload().field("fieldErrors").value());
    var recovered = replay.apply("P101", 10000, Map.of("inlet", .5), 1.00);
    assertEquals(new Float64Value(3), recovered.payload().field("ratio").value());
    replay.apply("P103", 0, Map.of("inlet", .5, "outlet", 1.2), .7);
    replay.apply("P103", 14999, Map.of("outlet", 1.3), .8);
    replay.apply("P103", 15000, Map.of("outlet", 1.4), null);
    replay.apply("P103", 16000, Map.of("inlet", .6), .8);

    var periodic = load("join", "periodic-asset", example("periodic-asset"), joinEdges);
    assertEquals("SAMPLING_CAPABILITY_MISSING", assertThrows(IllegalArgumentException.class, periodic::runner).getMessage());
  }

  @Test void exactPowerPackageReadsFrozenValuesOnly() throws Exception {
    var source = load("source", "asset-input", example("power-input"), new InputContracts(Map.of()));
    var calc = load("load", "field-arithmetic", example("load"), edges(source.node(), Map.of("input", "power")));
    assertEquals("%", calc.node().outputContracts().get("row").fields().get("load").unit());
    assertEquals(Map.of(GROUP, snapshot.ref().contentDigest()), calc.node().fixedDependencies());
    var runner = calc.runner();
    var next = snapshot(80);
    assertNotEquals(snapshot.ref().contentDigest(), next.ref().contentDigest());
    int index = 0;
    for (var pump : List.of("P101", "P102", "P103", "P101")) {
      double kw = List.of(60d, 50d, 24d, 60d).get(index);
      var group = sample(snapshot, pump, index, index * 1000, Map.of("power", kw));
      var result = calculate(runner, group, source.source(group).get(0).event().value());
      assertEquals(new Float64Value(index == 1 ? 50 : 80), result.payload().field("load").value());
      index++;
    }
    assertThrows(IllegalArgumentException.class, () -> source.source(sample(next, "P101", 5, 5000, Map.of("power", 60d))));
  }
}
