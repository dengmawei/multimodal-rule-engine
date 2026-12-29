package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.InMemoryJournal;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 对照独立双泵样本。只有入口日志、证明签发方和目录为受控依赖，不在测试中构造积分输入或计算面积。 */
class PowerGraphIT {
  private static final long BASE = 1_798_336_800_000L;
  private static final Path INPUT = Path.of("../build-support/local-integration/pump-samples/v2/two-minutes.json");
  private static final Path EXPECTED = Path.of("../docs/pump-samples/v2/two-minutes.csv");
  @TempDir Path root;

  @Test void local() throws Exception { replay(false); }
  @Test void external() throws Exception { replay(true); }

  private void replay(boolean external) throws Exception {
    var expected = new HashMap<String, String[]>();
    for (var line : Files.readAllLines(EXPECTED)) {
      var row = line.split(",", -1);
      if ("energy".equals(row[4])) assertNull(expected.put(row[3] + "/" + row[8], row));
    }
    assertEquals(Set.of("P101/60", "P102/60", "P101/120", "P102/120"), expected.keySet());

    try (var graph = new PowerGraphFixture(root, external, PowerSource.Evidence.MEASURED_GOOD);
         var host = graph.host(graph.subscription)) {
      var input = new Feed(graph, host);
      var latest = new HashMap<String, TextValue>();
      var identities = new HashSet<Identity>();
      var triggers = new HashSet<Identity>();
      for (var row : new JsonMapper().readTree(Files.readString(INPUT)).get("actions")) {
        if (row.has("sample")) {
          var seconds = row.get("sample").longValue();
          var device = row.at(external ? "/external/0" : "/local/0").stringValue();
          var pump = switch (device) {
            case "D1", "iot-801" -> "P101";
            case "D2", "iot-802" -> "P102";
            default -> throw new AssertionError(device);
          };
          var fields = row.get("fields");
          var raw = """
              {"deviceId":"%s","timestamp":%d,"properties":{"%s":%s,"%s":%s,"%s":%d,"%s":%d}}
              """.formatted((external ? "gateway-" : "D10") + pump.substring(3), BASE + seconds * 1000,
                  external ? "p_in" : "inlet", fields.get("inlet").stringValue(),
                  external ? "p_out" : "outlet", fields.get("outlet").stringValue(),
                  external ? "de" : "temp", fields.get("temperature").intValue(),
                  external ? "kw" : "power", fields.get("power").intValue());
          var frame = input.data(raw, Decision.BUFFERED);
          assertEquals(id(pump), frame.subject());
          assertEquals(4, frame.reading().report().points().size());
          assertEquals(List.of(id("power")), frame.points());
          var original = SamplingEventJsonCodec.sampleGroupId(frame.sample());
          assertTrue(identities.add(original));
          latest.put(pump, new TextValue(original.value()));
        } else if ("progress".equals(row.path("action").asString(""))) {
          int end = row.get("through").intValue();
          assertEquals(end == 60 ? 24 : 48, identities.size());
          assertEquals(24, input.state.items());
          for (int i = 0; i < 2; i++) {
            String pump = "P10" + (i + 1);
            var results = input.progress(i, end);
            assertEquals(1, results.size());
            var emission = results.get(0);
            assertTrue(triggers.add(emission.trigger()));
            var value = emission.value();
            var check = expected.remove(pump + "/" + end);
            assertNotNull(check);
            assertEquals(new TextValue(check[3]), value.entityKey());
            assertEquals("powerIntegral", value.recordKind());
            assertEquals(Set.of("GOOD"), value.quality().flags());
            assertEquals(stamp(end), value.eventTime());
            var fields = value.payload().values();
            assertEquals(stamp(Integer.parseInt(check[7])), fields.get("start"));
            assertEquals(stamp(Integer.parseInt(check[8])), fields.get("end"));
            assertEquals("kWh", check[11]);
            var amount = new DecimalValue(new BigDecimal(check[10]).setScale(6));
            assertEquals(new DecimalValue(new BigDecimal("1.000000")), amount);
            assertEquals(amount, fields.get("full"));
            assertEquals(amount, fields.get("confirmed"));
            assertEquals(new Int64Value(60000), fields.get("coveredMillis"));
            assertEquals(new Int64Value(0), fields.get("missingMillis"));
            assertEquals(latest.get(pump), fields.get("sampleId"));
            assertEquals(stamp(end - 5), fields.get("sampleTime"));
            assertEquals(stamp(end + 10), fields.get("validUntil"));
          }
        }
      }
      assertTrue(expected.isEmpty());
      assertEquals(4, triggers.size());
      assertEquals(50, identities.size());
      assertEquals(2, input.state.items());
      if (external) {
        var cursor = input.ingress.request(0).cursor();
        assertThrows(io.gewu.platform.json.WireException.class,
            () -> new Read(cursor, cursor.from(), raw(115, 600, ""), BASE + 190000));
      }
      String late = external ? """
          {"deviceId":"gateway-1","timestamp":%d,"properties":{"p_in":0.5,"p_out":1.2,"de":79,"kw":600}}
          """.formatted(BASE + 115000) : raw(115, 600, "");
      input.data(late, Decision.LATE);
      assertTrue(input.progress(0, 121).isEmpty());
      assertEquals(1, input.state.items());
    }
  }

  @Test void edgeReadingWaitsAndMissingMeasurementsExpire() throws Exception {
    try (var graph = new PowerGraphFixture(root, false, PowerSource.Evidence.MEASURED_GOOD);
         var host = graph.host(graph.subscription)) {
      var input = new Feed(graph, host);
      input.data(raw(0, 60, ""), Decision.BUFFERED);
      input.data(raw(60, 120, ""), Decision.BUFFERED);
      assertTrue(input.progress(0, 59).isEmpty());
      assertGap(input.progress(0, 60), 15000, "0.250000", "EXPIRED");
      assertEquals(1, input.state.items());
      assertGap(input.progress(0, 120), 15000, "0.500000", "EXPIRED");
    }
  }

  @Test void refreshDoesNotRenewAndBadReadingCutsTheHeldValue() throws Exception {
    try (var graph = new PowerGraphFixture(root, false, PowerSource.Evidence.PER_REPORT);
         var host = graph.host(graph.subscription)) {
      var input = new Feed(graph, host);
      String measured = ",\"measured\":true,\"quality\":\"GOOD\"";
      input.data(raw(0, 60, measured), Decision.BUFFERED);
      input.data(raw(10, 900, ",\"measured\":false,\"quality\":\"GOOD\""), Decision.BUFFERED);
      assertGap(input.progress(0, 60), 15000, "0.250000", "EXPIRED");
      input.data(raw(60, 60, measured), Decision.BUFFERED);
      var bad = input.data(raw(66, 60, ",\"measured\":true,\"quality\":\"BAD\""), Decision.BUFFERED);
      var record = graph.source.capture(bad.sample(), PartitionUpdate.decode(bad.source()));
      assertEquals(Set.of("BAD"), record.quality().flags());
      assertEquals(List.of(SamplingEventJsonCodec.sampleGroupId(bad.sample())), record.quality().origins());
      assertEquals(id("local"), record.trace().get("sourceInstance"));
      assertEquals(id("P101.power"), record.trace().get("businessPoint"));
      assertGap(input.progress(0, 120), 6000, "0.100000", "BAD_SAMPLE");

      input.data(raw(120, 60, ""), Decision.BUFFERED);
      assertEquals("POWER_EVIDENCE_REQUIRED",
          assertThrows(IllegalArgumentException.class, () -> input.progress(0, 180)).getMessage());
    }
  }

  @Test void rejectsUntrustedProgressAndBindingChanges() throws Exception {
    try (var graph = new PowerGraphFixture(root, false, PowerSource.Evidence.MEASURED_GOOD);
         var host = graph.host(graph.subscription)) {
      var input = new Feed(graph, host);
      var sub = graph.subscription;
      var branch = sub.branches().get(0);
      var changed = new IngressBranch(branch.stream(), branch.branchId(), branch.subject(), branch.policy(),
          branch.progress(), 0, 16000, branch.inputs());
      var wrong = Subscription.timed(sub.key(), sub.ingress(), sub.starts(), sub.stage(),
          List.of(changed, sub.branches().get(1)));
      assertThrows(SecurityException.class, () -> graph.host(wrong));
      var frame = input.data(raw(0, 60, ""), Decision.BUFFERED);
      assertThrows(IllegalArgumentException.class, () -> graph.source.capture(frame.sample(), new byte[]{1}));
      var replay = input.ingress.request(0);
      var conflict = new Read(new Cursor(sub.key(), 0, 0), 0, raw(0, 600, ""), BASE + 190000);
      assertEquals("INGRESS_SOURCE_CONFLICT", assertThrows(IllegalStateException.class,
          () -> replay.commit(conflict, batch -> fail("冲突不得提交"))).getMessage());
      input.authorized = false;
      assertThrows(SecurityException.class, () -> input.progress(0, 60));
      assertEquals(1, input.state.items());
    }
  }

  private static TimestampValue stamp(int seconds) { return new TimestampValue(BASE / 1000 + seconds, 0); }

  private static String raw(int second, int power, String metadata) {
    return """
        {"deviceId":"D101","timestamp":%d,"properties":{"inlet":0.5,"outlet":1.2,"temp":90,"power":%d%s}}
        """.formatted(BASE + second * 1000L, power, metadata);
  }

  private static void assertGap(List<Emission> emissions, long covered, String confirmed, String reason) {
    assertEquals(1, emissions.size());
    var value = emissions.get(0).value();
    assertEquals(Set.of("UNKNOWN"), value.quality().flags());
    var fields = value.payload().values();
    assertEquals(NullValue.INSTANCE, fields.get("full"));
    assertEquals(new DecimalValue(new BigDecimal(confirmed)), fields.get("confirmed"));
    assertEquals(new Int64Value(covered), fields.get("coveredMillis"));
    assertEquals(new Int64Value(60000 - covered), fields.get("missingMillis"));
    assertEquals(new TextValue(reason), fields.get("reason"));
  }

  private static final class Feed {
    final IngressRun ingress;
    final PowerGraphFixture graph;
    final ManagedTimeHost host;
    final long[] sequence = new long[2];
    Snapshot state;
    boolean authorized = true;
    long position;

    Feed(PowerGraphFixture graph, ManagedTimeHost host) {
      this.graph = graph;
      this.host = host;
      state = host.empty();
      var sub = graph.subscription;
      var owner = new PartitionCommit.Permit(sub.ingress(), 1, id("owner"));
      var journal = new InMemoryJournal().open(sub.start(), sub.version(), owner);
      ingress = new IngressRun(sub, graph.routes, (s, p) -> {
        assertEquals(sub, s);
        assertEquals(owner, p);
      }, owner, journal, (s, p, command) -> {
        if (!authorized) throw new SecurityException("PROGRESS_DENIED");
      }, Clock.fixed(Instant.ofEpochMilli(BASE + 200000), ZoneOffset.UTC));
    }

    Frame data(String raw, Decision decision) {
      var request = ingress.request(0);
      long offset = request.cursor().from();
      var read = new Read(request.cursor(), offset, raw, BASE + 190000);
      assertTrue(request.commit(read, batch -> assertEquals(1, batch.steps().get(0).downstream().size())));
      assertFalse(request.commit(read, batch -> fail("重发不得再提交")));
      var event = ingress.input(graph.partition, position++).orElseThrow();
      assertEquals(offset, event.trigger().offset());
      var result = host.apply(state, event);
      assertEquals(decision, result.decision());
      assertTrue(result.outputs().isEmpty());
      state = result.state();
      return Frame.decode(event.source());
    }

    List<Emission> progress(int index, int through) {
      var branch = graph.subscription.branches().get(index);
      var proof = new Proof(branch.inputs().get(0).lane(), ++sequence[index], ingress.next().get(0), BASE + through * 1000L);
      var marker = new Control(branch.stream(), Action.PROGRESS, List.of(proof), null, null, null);
      ingress.control(marker, batch -> assertEquals(1, batch.steps().get(0).downstream().size()));
      var event = ingress.input(graph.partition, position++).orElseThrow();
      var result = host.apply(state, event);
      assertEquals(Decision.CONTROL, result.decision());
      state = result.state();
      return result.outputs();
    }
  }
}
