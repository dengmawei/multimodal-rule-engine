package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.members.Samples.*;
import static io.gewu.examples.members.ArchiveTest.example;
import static org.junit.jupiter.api.Assertions.*;

class MemberSemanticsTest {
  private static final class Branch implements AutoCloseable {
    final Samples samples;
    final String field;
    final ResolvedNode joinNode;
    final TestHost host;
    final RelationGroup.Association join;
    SamplingGroup last;
    OutputRecord collection;

    Branch(Samples samples, String field) throws IOException {
      this.samples = samples;
      this.field = field;
      var planner = new RelationGroup();
      var config = example(field.equals("temp") ? "relation-group" : field + "-group");
      joinNode = plan(planner, "join", config, samples.input(field), samples.resource);
      host = new TestHost(joinNode, samples.resource);
      join = planner.create(joinNode, host);
      join.open();
    }

    void update(String pump, long now, long at, Double value) {
      last = samples.sample(pump, field, now, at, value);
      collection = null;
      join.onSamplingGroup(last, (port, result) -> {
        assertNull(collection);
        new EventRecordJsonCodec().requireContract(new EventRecord(id("set"), result, Map.of()),
            joinNode.outputContracts().get(port));
        collection = result;
      });
    }

    ResolvedNode stats(String options) throws IOException {
      var config = example(field.equals("temp") ? "set-statistics" : field + "-stats");
      if (!options.isEmpty()) config = config.substring(0, config.length() - 1) + "," + options + "}";
      return plan(new SetStatistics(), "stats", config, edge(joinNode, "members", "members"), samples.resource);
    }

    OutputRecord calculate(String options, String waiting, ObjectValue payload) throws IOException {
      var node = stats(options);
      var context = new TestHost(node, samples.resource);
      var aggregate = new SetStatistics().create(node, context);
      var results = new ArrayList<OutputRecord>();
      var row = new OutputRecord("COLLECTION", collection.entityKey(), collection.eventTime(), payload,
          collection.quality(), collection.change());
      var input = new InputEvent("members", new EventRecord(id("set"), row, Map.of()));
      var group = new SamplingGroup(node.nodeId(), last.groupId(), last.sampling(), List.of(input));
      aggregate.open();
      try {
        aggregate.onSamplingGroup(group, (port, output) -> {
          new EventRecordJsonCodec().requireContract(new EventRecord(id("result"), output, Map.of()),
              node.outputContracts().get(port));
          results.add(output);
        });
      } finally {
        aggregate.close();
      }
      assertTrue(context.state.isEmpty());
      if (waiting != null) {
        assertTrue(results.isEmpty());
        assertEquals("WAITING_MEMBERS", context.diagnostics.get(0).code());
        assertEquals(waiting, context.diagnostics.get(0).message());
        return null;
      }
      assertEquals(1, results.size());
      assertEquals(collection.entityKey(), results.get(0).entityKey());
      assertEquals(collection.eventTime(), results.get(0).eventTime());
      return results.get(0);
    }

    void waits(String options, String reason) throws IOException {
      calculate(options, reason, collection.payload());
    }

    ObjectValue result(String options) throws IOException {
      return calculate(options, null, collection.payload()).payload();
    }

    public void close() { join.close(); }
  }

  private static final String TWO = "\"policy\":\"MIN_COUNT\",\"minimum\":2";
  private static String coverage(String percent) {
    return "\"policy\":\"COVERAGE\",\"percent\":" + percent;
  }

  @Test void publishedMemberCasesMatchCallbacks() throws IOException {
    var fixture = JsonMapper.builder().build().readTree(Files.readString(Path.of("package/member-cases.json")));
    var relation = fixture.get("relation");
    var samples = new Samples(relation.get("group").asString(), 101, relation.get("expectedCount").asInt());
    samples.edges.clear();
    for (var pair : relation.get("edges"))
      samples.edges.add(new FrozenRelation.Edge(id(pair.get(0).asString()), id(pair.get(1).asString())));
    assertEquals(samples.resource, samples.project());

    for (var item : fixture.get("cases")) {
      var expected = item.get("expected");
      String field = item.get("field").asString();
      try (var b = new Branch(samples, field)) {
        var contract = b.joinNode.outputContracts().get("members").fields().get(field);
        assertEquals(item.get("unit").asString(), contract.unit());
        if (expected.has("rejection")) {
          var config = example(field.equals("temp") ? "set-statistics" : "dp-stats");
          assertEquals(expected.get("rejection").asString(), assertThrows(IllegalArgumentException.class, () ->
              plan(new SetStatistics(), "stats", config.replace("MEAN", item.get("method").asString()),
                  edge(b.joinNode, "members", "members"), samples.resource)).getMessage());
          continue;
        }

        int now = relation.get("ageMs").asInt();
        for (int i = 2; i >= 0; i--) {
          if (item.get("values").get(i).isNull()) continue;
          int at = now - item.get("ageMs").get(i).asInt();
          b.update(relation.get("members").get(i).asString(), field.equals("dp") ? now : at, at,
              item.get("values").get(i).asDouble());
        }
        String options = item.has("options") ? item.get("options").toString() : "{}";
        options = options.substring(1, options.length() - 1);
        if (expected.has("reason")) b.waits(options, expected.get("reason").asString());
        else {
          var result = b.result(options);
          assertEquals(new TextValue(expected.get("group").asString()), b.collection.entityKey());
          for (var key : List.of("mean", "min", "max", "sum"))
            if (expected.has(key)) assertEquals(new Float64Value(expected.get(key).asDouble()), result.field(key).value());
          for (var key : List.of("count", "participantCount", "expectedCount"))
            if (expected.has(key)) assertEquals(new Int32Value(expected.get(key).asInt()), result.field(key).value());
        }
      }
    }
  }

  @Test void twoPumpReplayAndNoRollbackOfExpiry() throws IOException {
    try (var b = new Branch(new Samples("G1", 101, 2), "temp")) {
      b.update("P101", 0, 0, 20d);
      b.waits("", "1/2 {P102=MISSING}");
      b.update("P102", 1000, 1000, 30d);
      assertEquals(new Float64Value(25), b.result("").field("mean").value());
      b.update("P101", 2000, 2000, 30d);
      assertEquals(new Float64Value(30), b.result("").field("mean").value());
      b.update("P102", 3000, 3000, 40d);
      assertEquals(new Float64Value(35), b.result("").field("mean").value());
      b.update("P102", 17000, 17000, 40d);
      b.waits("", "1/2 {P101=EXPIRED}");
      b.update("P101", 16999, 16999, 80d);
      assertNull(b.collection);
      assertEquals("LATE_GROUP", b.host.diagnostics.get(0).code());
      b.update("P102", 18000, 18000, 40d);
      b.waits("", "1/2 {P101=EXPIRED}");
    }
  }

  @Test void repeatedEdgesDoNotChangeIdentityButIndependentContributionChangesDo() throws IOException {
    var samples = new Samples("G1", 101, 3);
    samples.edges.remove(3);
    assertEquals(samples.resource.contentDigest(), samples.project().contentDigest());
    samples.contributions.put(id("P101"), id("shaft.new"));
    assertNotEquals(samples.resource.contentDigest(), samples.project().contentDigest());
    try (var b = new Branch(samples, "power")) {
      var stats = b.stats("");
      var changed = new TestHost(stats, samples.project());
      assertThrows(IllegalArgumentException.class, () -> new SetStatistics().create(stats, changed));
    }
  }

  @Test void planningRejectsOversizedMap() throws IOException {
    var samples = new Samples("G1", 1, 150);
    assertEquals("MEMBER_STATE_BUDGET", assertThrows(IllegalArgumentException.class, () ->
        plan(new RelationGroup(), "join", example("relation-group"), samples.input("temp"), samples.resource)).getMessage());
  }

  @Test void frozenFortyAndIndependentSixty() throws IOException {
    try (var b = new Branch(new Samples("GB20", 61, 40), "dp");
         var a = new Branch(new Samples("GA20", 1, 60), "dp")) {
      for (int i = 62; i <= 100; i++) b.update("P%03d".formatted(i), 12000, 12000, .80);
      b.waits("", "39/40 {P061=MISSING}");
      assertEquals(new Int32Value(40), b.result(coverage("97.5")).field("expectedCount").value());

      for (int i = 1; i <= 60; i++) a.update("P%03d".formatted(i), 12000, 12000, .75);
      assertEquals(new Int32Value(60), a.result("").field("count").value());
      assertEquals(new TextValue("GA20"), a.collection.entityKey());

      b.update("P061", 14999, 0, .70);
      assertEquals(new Int32Value(40), b.result("").field("count").value());
      b.update("P062", 15000, 12000, .80);
      b.waits("", "39/40 {P061=EXPIRED}");
      assertEquals(new Int32Value(39), b.result(TWO).field("participantCount").value());
      b.update("P061", 16000, 16000, .40);
      assertEquals(new Float64Value(.79), b.result("").field("mean").value());
      assertEquals(new TextValue("GB20"), b.collection.entityKey());
      assertEquals(40, b.host.state.size());
    }
  }

  @Test void deduplicatedMembershipAndExactThresholds() throws IOException {
    var samples = new Samples("G1", 101, 3);
    assertEquals(4, samples.edges.size());
    try (var b = new Branch(samples, "temp")) {
      assertEquals(3, b.joinNode.stateDescriptors().get(0).resourceLimit().maximumEntries());
      b.update("P101", 1000, 1000, 20d);
      b.update("P101", 1000, 1000, 30d);
      b.update("P102", 2000, 2000, 40d);
      b.waits("", "2/3 {P103=MISSING}");
      b.waits(coverage("67"), "2/3 {P103=MISSING}");
      b.waits(coverage("66.666667"), "2/3 {P103=MISSING}");
      assertEquals(new Float64Value(35), b.result(coverage("66.666666")).field("mean").value());
      var result = b.result(TWO);
      assertEquals(new Int32Value(2), result.field("count").value());
      assertEquals(new Int32Value(3), result.field("expectedCount").value());
      assertEquals(new Float64Value(30), result.field("min").value());
      assertEquals(new Float64Value(40), result.field("max").value());
      assertFalse(result.values().containsKey("temp"));
      b.update("P103", 3000, 3000, 35d);
      assertEquals(new Float64Value(35), b.result(coverage("100")).field("mean").value());
      assertThrows(IllegalArgumentException.class, () -> b.update("P104", 3000, 3000, 50d));
    }
  }

  @Test void invalidationLateAndFuture() throws IOException {
    try (var b = new Branch(new Samples("G1", 101, 3), "dp")) {
      b.update("P101", 0, 0, .70);
      b.update("P102", 0, 0, .80);
      b.update("P103", 0, 0, .75);
      assertEquals(new Float64Value(.75), b.result("").field("mean").value());
      b.update("P101", 1000, 1000, null);
      b.waits("", "2/3 {P101=UNAVAILABLE}");
      b.update("P101", 2000, 500, .25);
      assertNull(b.collection);
      assertEquals("LATE_MEMBER", b.host.diagnostics.get(0).code());
      b.update("P102", 15000, 0, .80);
      b.waits(coverage("1"), "0/3 {P101=UNAVAILABLE, P102=EXPIRED, P103=EXPIRED}");
      assertThrows(IllegalArgumentException.class, () -> b.update("P103", 16000, 16001, .75));
    }
  }

  @Test void powerSumButNoTemperatureOrDerivedSum() throws IOException {
    try (var b = new Branch(new Samples("G1", 101, 3), "power")) {
      b.update("P101", 100, 100, 60d);
      b.update("P102", 100, 100, 50d);
      b.update("P103", 100, 100, 24d);
      assertEquals(new Float64Value(134), b.result("").field("sum").value());
      assertEquals("kW", b.stats("").outputContracts().get("row").fields().get("sum").unit());
    }
    for (String field : List.of("temp", "dp")) {
      try (var b = new Branch(new Samples("G1", 101, 3), field)) {
        String config = example(field.equals("temp") ? "set-statistics" : "dp-stats");
        var edges = edge(b.joinNode, "members", "members");
        assertEquals("SUM_FORBIDDEN/" + field, assertThrows(IllegalArgumentException.class, () ->
            plan(new SetStatistics(), "stats", config.replace("MEAN", "SUM"), edges, b.samples.resource)).getMessage());
        for (var invalid : List.of(config.replace("\"join\"", "\"other\""),
            config.replace("\"" + field + "\"", "\"expectedCount\""), config.replace(field.equals("temp") ? "℃" : "MPa", "kW"))) {
          assertThrows(IllegalArgumentException.class, () -> plan(new SetStatistics(), "stats", invalid, edges, b.samples.resource));
        }
      }
    }
  }

  @Test void membershipAuthorizationAndRevision() throws IOException {
    var samples = new Samples("G1", 101, 3);
    var denied = new AssetBindingSnapshot.ReadScope(id("other"), Set.of(id("G1")));
    assertThrows(IllegalArgumentException.class, () ->
        FrozenRelation.project(RELATION, denied, samples.snapshot, samples.edges, Map.of()));
    var copy = new Samples("G1", 101, 2);
    try (var b = new Branch(samples, "temp")) {
      assertThrows(IllegalArgumentException.class, () ->
          new RelationGroup().create(b.joinNode, new TestHost(b.joinNode, copy.resource)));
      samples.contributions.put(id("P102"), id("shaft.P101"));
      assertThrows(IllegalArgumentException.class, samples::project);
      samples.contributions.put(id("P102"), id("shaft.P102"));
      samples.edges.add(new FrozenRelation.Edge(id("P101"), id("G2")));
      assertThrows(IllegalArgumentException.class, samples::project);
      samples.edges.removeIf(e -> e.member().equals(id("P101")));
      assertThrows(IllegalArgumentException.class, samples::project);
      b.update("P101", 100, 100, 30d);
      assertEquals(new Int32Value(3), b.collection.payload().field("expectedCount").value());
    }
  }

  @Test void malformedCollectionAndPoliciesRejected() throws IOException {
    try (var b = new Branch(new Samples("G1", 101, 3), "temp")) {
      b.update("P101", 100, 100, 30d);
      var bad = new TreeMap<>(b.collection.payload().values());
      var column = ((ListValue) bad.get("temp")).values();
      bad.put("temp", new ListValue(List.of(column.get(0), column.get(0), column.get(2))));
      assertThrows(IllegalArgumentException.class, () -> b.calculate(TWO, null, new ObjectValue(bad)));
      bad.put("temp", new ListValue(column.subList(0, 2)));
      bad.put("expectedCount", new Int32Value(2));
      assertThrows(IllegalArgumentException.class, () -> b.calculate(TWO, null, new ObjectValue(bad)));
      for (var policy : List.of(coverage("0"), coverage("101"), TWO.replace("2", "4"), TWO + ",\"percent\":67"))
        assertThrows(IllegalArgumentException.class, () -> b.stats(policy));
    }
  }
}
