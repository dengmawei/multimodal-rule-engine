package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import io.gewu.platform.json.*;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.fields.ArchiveTest.example;
import static io.gewu.examples.fields.Samples.*;
import static org.junit.jupiter.api.Assertions.*;

class FieldSemanticsTest {
  private final MultiRoleSnapshot snapshot = snapshot(75);
  private final ResourceSnapshot resource = resource(snapshot);
  private static final InputContracts NONE = new InputContracts(Map.of());
  private static final Map<String, String> PRESSURE = Map.of("inlet", "inlet", "outlet", "outlet");
  private long position;

  private static ResolvedNode plan(FieldPlan planner, String node, String raw, InputContracts inputs,
      ResourceSnapshot resource) {
    var document = new ConfigurationJsonCodec().canonicalize(raw);
    var type = planner.getClass().getAnnotation(SamplingEntry.class).operatorType();
    var ctx = new ResolveContext(id(node), REV, Map.of(GROUP, resource), CAPS, new ResolveContext.Binding(
        PackageDigest.ofBytes(new byte[0]), type, document.fingerprint()));
    var config = new ConfigView(document.value());
    var ports = planner.describePorts(config);
    inputs.byPort().forEach((port, edges) -> edges.forEach(edge -> assertNull(
        PlanningContractChecks.compare(ports.require(port).requirement(), edge.contract()))));
    var result = planner.resolve(ctx, config, inputs);
    if (!result.diagnostics().isEmpty()) throw new IllegalArgumentException(result.diagnostics().get(0).message());
    return result;
  }

  private final class Branch implements AutoCloseable {
    private final DataInput.Source source;
    private final SameAsset.Association join;
    private final TestHost association;
    private final Calculation.Compute calc;
    private final ResolvedNode calculation;
    private final List<OutputRecord> output = new ArrayList<>();

    Branch(SameAsset planner, String trigger, String arithmetic) throws IOException {
      var sourceNode = plan(new DataInput(), "source", example("asset-input"), NONE, resource);
      source = new DataInput().create(sourceNode, new TestHost(sourceNode, resource));
      var joinNode = plan(planner, "join", trigger, edges(sourceNode, PRESSURE), resource);
      association = new TestHost(joinNode, resource);
      join = planner.create(joinNode, association);
      calculation = plan(new Calculation(), "calc", arithmetic, edges(joinNode, Map.of("input", "row")), resource);
      calc = new Calculation().create(calculation, new TestHost(calculation, resource));
      source.open();
      join.open();
      calc.open();
    }

    public void close() { calc.close(); join.close(); source.close(); }

    void apply(long millis, Map<String, Double> values) {
      var incoming = sample(snapshot, "P101", ++position, millis, values);
      var roles = new ArrayList<InputEvent>();
      source.onSamplingGroup(incoming, (port, record) ->
          roles.add(new InputEvent(port, new EventRecord(id(port), record, Map.of()))));
      var group = new SamplingGroup(id("join"), incoming.groupId(), incoming.sampling(), roles);
      join.onSamplingGroup(group, (port, record) -> {
        var input = new InputEvent("input", new EventRecord(id("row"), record, Map.of()));
        calc.onSamplingGroup(new SamplingGroup(id("calc"), group.groupId(), group.sampling(), List.of(input)),
            (out, result) -> {
              new EventRecordJsonCodec().requireContract(new EventRecord(id("result"), result, Map.of()),
                  calculation.outputContracts().get(out));
              output.add(result);
            });
      });
    }

    void fire(int seconds) {
      var timer = association.timer;
      assertEquals(new TimestampValue(seconds, 0), timer.dueTime());
      association.timer = null;
      // SDK 时钟直接驱动同一行求值函数，不为定时动作伪造采集报文。
      join.onTimer(timer, (port, record) -> calc.evaluate(new EventRecord(id("tick"), record, Map.of()),
          (out, result) -> output.add(result)));
    }

    List<Double> values(String name) {
      return output.stream().map(row -> ((Float64Value) row.payload().field(name).value()).value()).toList();
    }
  }

  private static String extra(String json, String fields) {
    return json.substring(0, json.length() - 1) + "," + fields + "}";
  }

  @Test void anyAndSpecifiedTriggerRetainEachIndependentReport() throws Exception {
    var config = example("same-asset");
    var selected = extra(config, "\"trigger\":\"specified\",\"triggerRole\":\"outlet\"");
    for (String trigger : List.of(config, selected)) {
      try (var branch = new Branch(new SameAsset(), trigger, example("field-arithmetic"))) {
        branch.apply(0, Map.of("inlet", .5, "outlet", 1.2));
        branch.apply(8000, Map.of("outlet", 1.5));
        branch.apply(8000, Map.of("inlet", .65));
        branch.apply(9000, Map.of("outlet", 1.6));
        assertEquals(trigger.equals(config) ? List.of(.7, 1d, .85, .95) : List.of(.7, 1d, .95), branch.values("dp"));
        assertEquals(branch.output.size(), branch.output.stream().map(row -> row.payload().field("sampleGroup").value())
            .distinct().count());
      }
    }
  }

  @Test void periodicClockKeepsSourceTimesAndStopsAtExpiry() throws Exception {
    try (var branch = new Branch(new PeriodicAsset(), example("periodic-asset"), example("field-arithmetic"))) {
      branch.apply(0, Map.of("inlet", .5, "outlet", 1.2));
      branch.apply(3000, Map.of("outlet", 1.35));
      branch.apply(4000, Map.of("inlet", .60));
      assertTrue(branch.output.isEmpty());
      branch.fire(5);
      branch.apply(8000, Map.of("inlet", .65, "outlet", 1.5));
      branch.fire(10);
      branch.fire(15);
      branch.fire(20);
      branch.fire(25);
      assertNull(branch.association.timer);
      assertEquals(List.of(.60, .65, .65, .65), branch.values("inlet"));
      assertEquals(List.of(1.35, 1.5, 1.5, 1.5), branch.values("outlet"));
      assertEquals(List.of(.75, .85, .85, .85), branch.values("dp"));
      var row = new EventRecord(id("first"), branch.output.get(0), Map.of());
      assertEquals(new TimestampValue(4, 0), FieldPlan.original(row, "inlet"));
      assertEquals(new TimestampValue(3, 0), FieldPlan.original(row, "outlet"));
      assertEquals(new TimestampValue(5, 0), row.eventTime());
      assertEquals("STALE_FIELD", branch.association.diagnostics.get(0).code());
    }
  }

  @Test void retainedFieldsAndMetadataMatchResolvedOutput() throws Exception {
    var config = example("field-arithmetic");
    var modes = Map.of(config, Set.of("inlet", "outlet"),
        extra(config, "\"retain\":\"results\""), Set.<String>of(),
        extra(config, "\"retain\":\"selected\",\"selected\":[\"outlet\"]"), Set.of("outlet"));
    for (var mode : modes.entrySet()) {
      try (var branch = new Branch(new SameAsset(), example("same-asset"), mode.getKey())) {
        branch.apply(0, Map.of("inlet", .5, "outlet", 1.2));
        branch.apply(8000, Map.of("outlet", 1.5, "inlet", .65));
        assertEquals(List.of(.7, .85), branch.values("dp"));
        assertEquals(List.of(.85, 1.075), branch.values("mid"));
        var expected = new HashSet<>(mode.getValue());
        expected.addAll(Set.of("sampleGroup", "fieldTimes", "changedRoles", "fieldErrors", "dp", "mid", "ratio"));
        var payload = branch.output.get(0).payload();
        assertEquals(expected, payload.values().keySet());
        assertEquals(expected, branch.calculation.outputContracts().get("row").fields().keySet());
        assertEquals(new ListValue(List.of(new TextValue("inlet"), new TextValue("outlet"))),
            payload.field("changedRoles").value());
        var port = SamplingPort.from(id("calc"), branch.calculation.portShape().require("row"));
        var ref = new SamplingPort.FieldRef(id("calc"), id("row"), id("dp"));
        assertEquals("MPa", port.require(ref).unit());
        assertThrows(IllegalArgumentException.class, () ->
            port.require(new SamplingPort.FieldRef(id("other"), id("row"), id("dp"))));
      }
    }
  }

  @Test void rejectStaticZerosSelfReferencesUnitDriftAndBadRetention() throws Exception {
    String config = example("field-arithmetic");
    for (String bad : List.of(config.replace("outlet - inlet", "dp * 3"),
        config.replace("outlet / inlet", "mid * 2"), config.replace("outlet / inlet", "outlet / (1 - 1)"),
        config.replace("outlet - inlet", "outlet + 2"), config.replace("outlet - inlet", "system(outlet)"),
        config.replace("outlet - inlet", "4 * 5"), config.replace("\"dp\"", "\"inlet\""),
        extra(config, "\"retain\":\"selected\",\"selected\":[\"removed\"]"))) {
      var result = new Calculation().validateConfig(new ConfigView(new ConfigurationJsonCodec().canonicalize(bad).value()));
      assertFalse(result.valid(), bad);
    }

    var source = plan(new DataInput(), "source", example("power-input"), NONE, resource);
    var inputs = edges(source, Map.of("input", "power"));
    var load = example("load");
    var zero = resource(snapshot(0));
    assertEquals("FIXED_DIVISOR/P101/load", assertThrows(IllegalArgumentException.class,
        () -> plan(new Calculation(), "calc", load, inputs, zero)).getMessage());
    assertEquals("POSITIVE_ATTRIBUTE/P101/rated", assertThrows(IllegalArgumentException.class,
        () -> plan(new Calculation(), "calc", load, inputs, resource(snapshot(-5)))).getMessage());
    assertThrows(IllegalArgumentException.class,
        () -> plan(new Calculation(), "calc", load.replace("source", "other"), inputs, resource));
    assertThrows(IllegalArgumentException.class, () -> plan(new DataInput(), "source", example("asset-input"),
        NONE, FrozenAssets.project(snapshot, Set.of("readAttributes"))));
    assertThrows(IllegalArgumentException.class, () -> plan(new DataInput(), "source",
        example("asset-input").replace("MPa", "bar"), NONE, resource));
  }

  @Test void repeatedOperandsAndOrderDoNotChangeFieldIdentityOrLeakFailures() throws Exception {
    var original = example("field-arithmetic");
    var config = original.replace("outlet / inlet", "outlet * 3")
        .replace("outlet - inlet", "outlet - inlet + outlet - outlet");
    var tree = tools.jackson.databind.json.JsonMapper.builder().build().readTree(config);
    var rows = (tools.jackson.databind.node.ArrayNode) tree.get("formulas");
    rows.add(rows.remove(0));
    var reversed = tree.toString();
    for (var raw : List.of(config, reversed)) {
      try (var branch = new Branch(new SameAsset(), example("same-asset"), raw)) {
        branch.apply(0, Map.of("inlet", .5, "outlet", 1.2));
        assertEquals(List.of(.7), branch.values("dp"));
        assertEquals(List.of(3.6), branch.values("ratio"));
        branch.apply(1000, Map.of("inlet", 1d, "outlet", Double.MAX_VALUE));
        var payload = branch.output.get(1).payload();
        assertEquals(NullValue.INSTANCE, payload.field("ratio").value());
        assertEquals(new Float64Value(Double.MAX_VALUE), payload.field("dp").value());
        assertEquals(new ListValue(List.of(new TextValue("ratio/OVERFLOW"))), payload.field("fieldErrors").value());
      }
    }
  }

  @Test void directoryEditDoesNotTriggerOrRebindRunningOperator() throws Exception {
    var source = plan(new DataInput(), "source", example("power-input"), NONE, resource);
    var inputs = edges(source, Map.of("input", "power"));
    var node = plan(new Calculation(), "calc", example("load"), inputs, resource);
    var calc = new Calculation().create(node, new TestHost(node, resource));
    var results = new ArrayList<OutputRecord>();
    var input = new DataInput().create(source, new TestHost(source, resource));
    calc.open();
    input.open();
    try {
      applyPower(snapshot, input, calc, results, 1);
      var revised = snapshot(80);
      var next = resource(revised);
      assertThrows(IllegalArgumentException.class, () -> new Calculation().create(node, new TestHost(node, next)));
      assertThrows(IllegalArgumentException.class, () -> applyPower(revised, input, calc, results, 2));
      assertEquals(1, results.size());
      applyPower(snapshot, input, calc, results, 3);
      assertEquals(new Float64Value(80), results.get(0).payload().field("load").value());
      assertEquals(new Float64Value(80), results.get(1).payload().field("load").value());

      var nextSource = plan(new DataInput(), "source", example("power-input"), NONE, next);
      var nextNode = plan(new Calculation(), "calc", example("load"), edges(nextSource, Map.of("input", "power")), next);
      var newInput = new DataInput().create(nextSource, new TestHost(nextSource, next));
      var newCalc = new Calculation().create(nextNode, new TestHost(nextNode, next));
      newInput.open();
      newCalc.open();
      try {
        assertEquals(2, results.size());
        applyPower(revised, newInput, newCalc, results, 4);
        assertEquals(new Float64Value(75), results.get(2).payload().field("load").value());
      } finally {
        newInput.close();
        newCalc.close();
      }
    } finally {
      input.close();
      calc.close();
    }
  }

  private void applyPower(MultiRoleSnapshot assets, DataInput.Source input, Calculation.Compute calc,
      List<OutputRecord> results, int offset) {
    var group = sample(assets, "P101", offset, offset * 1000L, Map.of("power", 60d));
    var readings = new ArrayList<InputEvent>();
    input.onSamplingGroup(group, (port, record) ->
        readings.add(new InputEvent("input", new EventRecord(id("power"), record, Map.of()))));
    calc.onSamplingGroup(new SamplingGroup(id("calc"), group.groupId(), group.sampling(), readings),
        (port, result) -> results.add(result));
  }
}
