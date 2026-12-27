package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.members.ArchiveTest.example;
import static io.gewu.examples.members.Samples.*;
import static org.junit.jupiter.api.Assertions.*;

/** 同一采样分别交给旧包和增量实现。比较整个输出信封、等待原因、失效边界和无结果轮次。 */
class IncrementalEquivalenceTest {
  private record Result(List<OutputRecord> rows, List<Diagnostic> diagnostics) {
    String summary() {
      if (rows.isEmpty()) {
        var diagnostic = diagnostics.get(0);
        return diagnostic.code() + " " + diagnostic.message();
      }
      var fields = rows.get(0).payload();
      return ((Int32Value) fields.field("participantCount").value()).value() + "/"
          + ((Int32Value) fields.field("expectedCount").value()).value() + " "
          + ((Float64Value) fields.field("mean").value()).value();
    }
  }

  private static final class Pathway implements AutoCloseable {
    final TestHost relation;
    final TestHost totals;
    final SamplingGroupOperator join;
    final SamplingGroupOperator stats;

    Pathway(Samples samples, String field, String options, MemberPlan grouping, MemberPlan statistics)
        throws IOException {
      var config = example(field.equals("temp") ? "relation-group" : "dp-group");
      var node = plan(grouping, "join", config, samples.input(field), samples.resource);
      relation = new TestHost(node, samples.resource);
      var metrics = example("mean-count").replace("temp", field).replace("℃", field.equals("temp") ? "℃" : "MPa");
      if (!options.isEmpty()) metrics = metrics.substring(0, metrics.length() - 1) + "," + options + "}";
      var aggregate = plan(statistics, "stats", metrics, edge(node, "members", "members"), samples.resource);
      totals = new TestHost(aggregate, samples.resource);
      join = (SamplingGroupOperator) grouping.create(node, relation);
      stats = (SamplingGroupOperator) statistics.create(aggregate, totals);
      join.open();
      stats.open();
    }

    Result run(SamplingGroup sample) {
      relation.diagnostics.clear();
      totals.diagnostics.clear();
      var rows = new ArrayList<OutputRecord>();
      join.onSamplingGroup(sample, (port, set) -> {
        var input = new InputEvent(port, new EventRecord(sample.groupId(), set, Map.of()));
        var group = new SamplingGroup(id("stats"), sample.groupId(), sample.sampling(), List.of(input));
        stats.onSamplingGroup(group, (name, row) -> rows.add(row));
      });
      var diagnostics = new ArrayList<>(relation.diagnostics);
      diagnostics.addAll(totals.diagnostics);
      return new Result(rows, diagnostics);
    }

    public void close() {
      stats.close();
      join.close();
    }
  }

  private static final class Comparison implements AutoCloseable {
    final Samples samples;
    final String field;
    final Pathway full;
    final Pathway delta;
    final List<String> trace = new ArrayList<>(List.of("member\tnowMs\toriginalMs\tinput\tfull\tincremental"));

    Comparison(int count, String field, String options) throws IOException {
      samples = new Samples("U01", 101, count);
      this.field = field;
      full = new Pathway(samples, field, options, new RelationGroup(), new SetStatistics());
      delta = new Pathway(samples, field, options, new IncrementalRelation(), new IncrementalStatistics());
    }

    Result update(int pump, long now, long original, Double value) {
      var sample = samples.sample("P" + pump, field, now, original, value);
      var reference = full.run(sample);
      var actual = delta.run(sample);
      assertEquals(reference, actual, () -> pump + " @" + now + " " + sample.groupId());
      trace.add("P" + pump + "\t" + now + "\t" + original + "\t" + value
          + "\t" + reference.summary() + "\t" + actual.summary());
      return actual;
    }

    void expect(int pump, long now, long original, Double value, int count, double mean) {
      var result = update(pump, now, original, value);
      assertTrue(result.diagnostics().isEmpty());
      assertEquals(1, result.rows().size());
      var row = result.rows().get(0);
      assertEquals(time(now), row.eventTime());
      assertEquals(new TextValue("U01"), row.entityKey());
      assertEquals(new Float64Value(mean), row.payload().field("mean").value());
      assertEquals(new Int32Value(count), row.payload().field("count").value());
      assertEquals(new Int32Value(count), row.payload().field("participantCount").value());
      assertEquals(new Int32Value(samples.contributions.size()), row.payload().field("expectedCount").value());
    }

    public void close() {
      full.close();
      delta.close();
    }
  }

  private static void waiting(Result result, String reason) {
    assertTrue(result.rows().isEmpty());
    assertEquals("WAITING_MEMBERS", result.diagnostics().get(0).code());
    assertEquals(reason, result.diagnostics().get(0).message());
  }

  @Test void independentTwoPumpReports() throws IOException {
    var root = Path.of("../../build-support/local-integration/pump-samples/v2");
    for (String scenario : List.of("unit-temperature-on-time", "two-minutes")) {
      var fixture = JsonMapper.builder().build().readTree(Files.readString(root.resolve(scenario + ".json")));
      try (var compare = new Comparison(2, "temp", "")) {
        int samples = 0;
        for (var item : fixture.get("actions")) {
          if (!item.has("sample") || item.get("sample").asInt() >= 120) continue;
          int pump = Map.of("D1", 101, "D2", 102).get(item.get("local").get(0).asString());
          long now = 1000L * item.get("sample").asLong();
          double value = item.get("fields").get("temperature").asDouble();
          if (++samples == 1) {
            waiting(compare.update(pump, now, now, value), "1/2 {P102=MISSING}");
            continue;
          }
          double mean = scenario.equals("two-minutes")
              ? (now < 75000 ? 90 : now == 75000 && pump == 101 ? 84.5 : 79)
              : List.of(25d, 30d, 35d).get(samples - 2);
          compare.expect(pump, now, now, value, 2, mean);
        }
        assertEquals(scenario.equals("two-minutes") ? 48 : 4, samples);
        Files.write(Path.of("target", scenario + ".tsv"), compare.trace);
      }
    }
  }

  @Test void expiryRefreshInvalidationAndLateRows() throws IOException {
    try (var compare = new Comparison(40, "dp", "")) {
      compare.update(101, 0, 0, .70);
      for (int i = 102; i < 140; i++) compare.update(i, 12000, 12000, .80);
      compare.expect(140, 12000, 12000, .80, 40, .7975);
      compare.expect(102, 14999, 12000, .80, 40, .7975);
      waiting(compare.update(102, 15000, 12000, .80), "39/40 {P101=EXPIRED}");
      waiting(compare.update(102, 15001, 12000, .80), "39/40 {P101=EXPIRED}");
      compare.expect(101, 16000, 16000, .40, 40, .79);
      waiting(compare.update(101, 17000, 17000, null), "39/40 {P101=UNAVAILABLE}");
      assertEquals("LATE_MEMBER", compare.update(101, 18000, 16000, .70).diagnostics().get(0).code());
      assertEquals("LATE_GROUP", compare.update(102, 16000, 16000, .70).diagnostics().get(0).code());
      compare.expect(101, 18000, 17000, .40, 40, .79);
      Files.write(Path.of("target", "forty-members.tsv"), compare.trace);
    }
    try (var compare = new Comparison(2, "temp", "\"policy\":\"MIN_COUNT\",\"minimum\":1")) {
      compare.expect(101, 0, 0, 10d, 1, 10);
      compare.expect(102, 0, 0, 40d, 2, 25);
      compare.expect(101, 9000, 9000, 30d, 2, 35);
      compare.expect(101, 15000, 15000, 30d, 1, 30);
      compare.expect(101, 24000, 24000, 30d, 1, 30);
      assertThrows(io.gewu.platform.json.WireException.class,
          () -> compare.update(101, 39000, 39000, null));
    }
    // 直接测点不允许空值。可空的派生行承担显式撤销，原时间仍参与后续迟到判定。
    try (var compare = new Comparison(2, "dp", "\"policy\":\"MIN_COUNT\",\"minimum\":1")) {
      compare.expect(101, 0, 0, .7, 1, .7);
      compare.expect(102, 0, 0, .9, 2, .8);
      waiting(compare.update(101, 15000, 15000, null), "0/2 {P101=UNAVAILABLE, P102=EXPIRED}");
    }
  }

  @Test void exactCoverageAndCancellation() throws IOException {
    try (var compare = new Comparison(3, "temp", "\"policy\":\"COVERAGE\",\"percent\":67")) {
      compare.update(101, 0, 0, 1e100);
      waiting(compare.update(102, 0, 0, 2d), "2/3 {P103=MISSING}");
      compare.expect(103, 0, 0, -1e100, 3, 2d / 3);
      compare.expect(101, 1, 1, 1d, 3, -1e100 / 3);
      compare.expect(103, 1, 1, 3d, 3, 2);
      compare.expect(103, 1, 1, 3d, 3, 2);
      waiting(compare.update(102, 15001, 15001, 2d), "1/3 {P101=EXPIRED, P103=EXPIRED}");
    }
  }

  @Test void seededComparisonIncludesExpiredArrivalsAndReplacements() throws IOException {
    for (var policy : List.of("", "\"policy\":\"COVERAGE\",\"percent\":66.66",
        "\"policy\":\"MIN_COUNT\",\"minimum\":2")) {
      try (var compare = new Comparison(6, "dp", policy)) {
        var random = new Random(159);
        long now = 30000;
        for (int i = 0; i < 1200; i++) {
          now += random.nextInt(3000);
          long at = now - (i % 5 == 0 ? random.nextInt(20000) : 0);
          compare.update(101 + random.nextInt(6), now, at,
              i % 17 == 0 ? null : (random.nextInt(401) - 200) / 100d);
        }
      }
    }
  }

  @Test void refuseWrongPairUnsupportedMetricsAndChangedRoster() throws IOException {
    var samples = new Samples("U01", 101, 3);
    var join = plan(new IncrementalRelation(), "join", example("relation-group"), samples.input("temp"), samples.resource);
    var full = plan(new RelationGroup(), "join", example("relation-group"), samples.input("temp"), samples.resource);
    var input = edge(join, "members", "members");
    assertEquals("INCREMENTAL_METHOD", assertThrows(IllegalArgumentException.class, () ->
        plan(new IncrementalStatistics(), "stats", example("set-statistics"), input, samples.resource)).getMessage());
    for (var method : List.of("MIN", "MAX", "SUM")) {
      assertEquals("INCREMENTAL_METHOD", assertThrows(IllegalArgumentException.class, () ->
          plan(new IncrementalStatistics(), "stats", example("mean-count").replace("MEAN", method),
              input, samples.resource)).getMessage());
    }
    var config = new io.gewu.platform.json.ConfigurationJsonCodec().canonicalize(example("mean-count"));
    var context = new ResolveContext(id("stats"), REV, Map.of(RELATION, samples.resource),
        Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1"),
        new ResolveContext.Binding(PackageDigest.ofBytes(new byte[0]), "collection.statistics", config.fingerprint()));
    var denied = new IncrementalStatistics().resolve(context, new ConfigView(config.value()), input);
    assertEquals("MEMBER_CAPABILITY_MISSING", denied.diagnostics().get(0).message());
    assertEquals("FIELD_CONTRACT/changes", assertThrows(IllegalArgumentException.class, () ->
        plan(new IncrementalStatistics(), "stats", example("mean-count"), edge(full, "members", "members"),
            samples.resource)).getMessage());
    assertEquals("FIELD_CONTRACT/temp", assertThrows(IllegalArgumentException.class, () ->
        plan(new SetStatistics(), "stats", example("mean-count"), input, samples.resource)).getMessage());
    var changed = new Samples("U01", 102, 3);
    assertEquals("RELATION_CHANGED", assertThrows(IllegalArgumentException.class, () ->
        new IncrementalRelation().create(join, new TestHost(join, changed.resource))).getMessage());
    assertEquals("CHANGES_ORIGIN", assertThrows(IllegalArgumentException.class, () ->
        plan(new IncrementalStatistics(), "stats", example("mean-count"), input, changed.resource)).getMessage());
  }

  @Test void rejectAlteredCountDuplicateMemberAndRepeatedDeltaBeforeWriting() throws IOException {
    try (var compare = new Comparison(2, "temp", "")) {
      var sample = compare.samples.sample("P101", "temp", 1, 1, 10d);
      var branch = compare.delta;
      var records = new ArrayList<OutputRecord>();
      branch.join.onSamplingGroup(sample, (port, row) -> records.add(row));
      var original = records.get(0);
      var fields = new TreeMap<>(original.payload().values());
      Runnable apply = () -> {
        var set = new OutputRecord(original.recordKind(), original.entityKey(), original.eventTime(),
            new ObjectValue(fields), original.quality(), original.change());
        var input = new InputEvent("members", new EventRecord(sample.groupId(), set, Map.of()));
        var group = new SamplingGroup(id("stats"), sample.groupId(), sample.sampling(), List.of(input));
        branch.stats.onSamplingGroup(group, (port, row) -> fail("未齐员不应发结果"));
      };

      fields.put("expectedCount", new Int32Value(1));
      assertEquals("EXPECTED_COUNT_CHANGED", assertThrows(IllegalArgumentException.class, apply::run).getMessage());
      fields.putAll(original.payload().values());
      fields.put("participantCount", new Int32Value(2));
      assertEquals("CHANGES_COUNT", assertThrows(IllegalArgumentException.class, apply::run).getMessage());
      fields.putAll(original.payload().values());
      var change = ((ListValue) fields.get("changes")).values().get(0);
      fields.put("changes", new ListValue(List.of(change, change)));
      assertEquals("INVALID_MEMBER/P101", assertThrows(IllegalArgumentException.class, apply::run).getMessage());
      assertTrue(branch.totals.state.isEmpty());

      fields.putAll(original.payload().values());
      apply.run();
      var committed = Map.copyOf(branch.totals.state);
      assertEquals("CHANGES_DISCONTINUITY", assertThrows(IllegalArgumentException.class, apply::run).getMessage());
      assertEquals(committed, branch.totals.state);
    }
  }
}
