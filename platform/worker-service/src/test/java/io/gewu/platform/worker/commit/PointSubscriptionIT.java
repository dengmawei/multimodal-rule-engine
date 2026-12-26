package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.PointSubscriptionTest.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PointEvent;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PointSubscription.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 独占 Kafka。控制许可与原尝试保管由夹具提供，生产输入独立取自已冻结的压差序列。 */
class PointSubscriptionIT {
  private final List<PartitionBatch> retained = new ArrayList<>();
  private final List<Map<String, Object>> trace = new ArrayList<>();
  private final List<Map<String, Object>> cursors = new ArrayList<>();

  private PointSubscription open(PartitionJournal journal, Permit owner) {
    return new PointSubscription(journal, owner, route(DP), retained::add);
  }

  private void record(String action, PartitionJournal journal, Permit owner, Progress progress) {
    var row = new LinkedHashMap<String, Object>();
    row.put("action", action);
    row.put("owner", owner);
    row.put("boundary", journal.recoveryHead(owner));
    if (progress != null) {
      row.put("confirmed", progress.confirmed());
      row.put("outputPositions", outputs(journal).stream().map(PointEvent::position).toList());
    }
    trace.add(row);
  }

  private void cursor(String id, String mode, Progress progress) {
    cursors.add(Map.of("id", id, "mode", mode, "startAfter", progress.initial().startAfter(),
        "confirmed", progress.confirmed(), "resumeAfter", progress.resumeAfter(), "resumeThrough", progress.resumeThrough()));
  }

  @Test void independentTakeoverAndHundredPumps() throws Exception {
    var path = Path.of("../operator-examples/result-output/verify/joint/joint-clock.csv");
    var rows = Files.readAllLines(path).stream().filter(s -> s.startsWith("point,")).map(s -> s.split(",")).toList();
    var inputs = IntStream.range(0, rows.size()).mapToObj(i -> {
      var row = rows.get(i);
      return publish(DP, i, Long.parseLong(row[1]), Long.parseLong(row[3]), row[4], row[5]);
    }).toList();
    assertEquals(5, inputs.size());
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var up = kafka.newLog();
      var resident = kafka.newLog();
      var recovery = kafka.newLog();
      var first = kafka.newLog();
      var fork = kafka.newLog();
      var d = owner("D2", 2);
      List<PointEvent> expected;
      try (var u = kafka.open(up, zero(U), VERSION, U);
           var one = kafka.open(resident, zero(D1), VERSION, D1);
           var fresh = kafka.open(first, zero(FIRST), VERSION, FIRST)) {
        var stream = u.trackPoints(U, List.of(DP), new Gate());
        var live = open(one, D1);
        live.start(stream, ZERO);
        try (var two = kafka.open(recovery, zero(D2), VERSION, D2);
             var offline = kafka.open(fork, zero(D2), VERSION, D2)) {
          var reader = open(two, D2);
          var lagging = open(offline, D2);
          reader.start(stream, ZERO);
          lagging.start(stream, ZERO);
          submit(u, U, inputs.get(0));
          live.poll(stream, 1);
          lagging.poll(stream, 1);
          record("pause", two, D2, reader.poll(stream, 1));
          assertEquals(1, outputs(two).size());
        }

        submit(u, U, inputs.get(1), inputs.get(2), inputs.get(3));
        record("D2 offline", u, U, null);
        record("D2 offline", one, D1, live.poll(stream, 10));
        var newcomer = open(fresh, FIRST);
        var initial = newcomer.start(stream, ZERO.plusSeconds(7));
        assertEquals("0.75", initial.initial().value());
        assertEquals(4, initial.confirmed());
        assertTrue(outputs(fresh).isEmpty());
        record("initialize", fresh, FIRST, initial);
        try (var two = kafka.open(recovery, zero(D2), VERSION, d)) {
          var reader = open(two, d);
          var resumed = reader.resume(stream);
          assertEquals(1, resumed.resumeAfter());
          assertEquals(4, resumed.resumeThrough());
          assertEquals(3, reader.poll(stream, 2).confirmed());
          submit(u, U, inputs.get(4));
          var caughtUp = reader.poll(stream, 2);
          assertEquals(4, caughtUp.confirmed());
          record("catch up", two, d, caughtUp);
          assertEquals(5, reader.poll(stream, 2).confirmed());
          assertEquals(5, live.poll(stream, 2).confirmed());
          assertEquals(5, newcomer.poll(stream, 2).confirmed());
          expected = stream.read(DP.point(), id("D1"), u.head(), 0, 5).events();
          assertEquals(List.of("0.65", "0.8", "0.75", "0.75", "0.85"), expected.stream().map(PointEvent::value).toList());
        }
      }

      var second = owner("U", 2);
      var readers = List.of(owner("D1", 2), owner("first", 2), owner("D2", 3));
      try (var u = kafka.open(up, zero(U), VERSION, second)) {
        var stream = u.trackPoints(second, List.of(DP), new Gate(), 3);
        record("reopen", u, second, null);
        assertEquals(expected.subList(2, 5), stream.read(DP.point(), id("D1"), u.head(), 2, 5).events());
        for (int i = 0; i < readers.size(); i++) {
          var owner = readers.get(i);
          try (var journal = kafka.open(List.of(resident, first, recovery).get(i), zero(owner), VERSION, owner)) {
            var reader = open(journal, owner);
            var progress = reader.progress().orElseThrow();
            assertEquals(5, progress.confirmed());
            assertEquals(i == 1 ? expected.subList(4, 5) : expected, outputs(journal));
            cursor(List.of("resident", "first", "restored").get(i), List.of("RESIDENT", "FIRST", "RESTORED").get(i), progress);
            record("replay", journal, owner, progress);
            reader.resume(stream);
            var head = journal.head();
            reader.poll(stream, 10);
            assertEquals(head, journal.head());
          }
        }

        try (var offline = kafka.open(fork, zero(D2), VERSION, d)) {
          var reader = open(offline, d);
          var head = offline.head();
          var gap = assertThrows(Gap.class, () -> reader.resume(stream));
          assertEquals(2, gap.from);
          assertEquals(2, gap.through);
          assertEquals(head, offline.head());
          assertEquals(1, reader.progress().orElseThrow().confirmed());
          record(gap.getMessage(), offline, d, reader.progress().orElseThrow());
        }
      }

      hundred(kafka);
      var result = Map.of("events", expected, "cursors", cursors, "trace", trace);
      Files.writeString(Path.of("target/point-subscriptions.json"),
          JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
    }
  }

  private void hundred(SchedulerKafka kafka) throws Exception {
    var all = IntStream.rangeClosed(1, 100).filter(n -> n != 62).mapToObj(PointSubscriptionTest::binding).toList();
    var down = kafka.newLog();
    try (var one = kafka.open(down, zero(D1), VERSION, D1)) {
      direct(one, 0);
      assertEquals(Map.of("P062", "0.80"), members(one));
      var up = kafka.newLog();
      try (var u = kafka.open(up, zero(U), VERSION, U)) {
        var stream = u.trackPoints(U, all, new Gate());
        var readers = all.stream().map(b -> new PointSubscription(one, D1, route(b), retained::add)).toList();
        readers.forEach(s -> s.start(stream, ZERO));
        var steps = IntStream.range(0, 99).mapToObj(i -> publish(all.get(i), i, i,
            i == 60 ? 0 : 12, i == 60 ? "0.70" : "0.80", "pump-" + i)).toArray(Step[]::new);
        submit(u, U, steps);
        readers.forEach(s -> s.poll(stream, 1));
        checkGroup(one, 40, "0.7975");
        assertTrue(stream.due(ZERO.plusSeconds(15).minusNanos(1)).isEmpty());
        submit(u, U, stream.due(ZERO.plusSeconds(15)).orElseThrow());
        readers.get(60).poll(stream, 1);
        checkGroup(one, 39, null);
        submit(u, U, publish(all.get(60), 99, 99, 16, "0.40", "recovery"));
        readers.get(60).poll(stream, 1);
        checkGroup(one, 40, "0.79");
      }
      // 生产者已关闭，直报仍由消费者的独立许可接管。
      direct(one, 1);
      checkGroup(one, 40, "0.79");
      record("U stopped, direct still active", one, D1, null);
    }
    try (var restored = kafka.open(down, zero(D1), VERSION, owner("D1", 2))) {
      checkGroup(restored, 40, "0.79");
      assertEquals(103, restored.head().nextPosition());
    }
  }

  private void direct(PartitionJournal one, int offset) {
    var trigger = new Trigger(id("direct"), 0, offset, id("P062"), id("GB20"));
    submit(one, D1, new Step(one.head().nextPosition(), Kind.INPUT, trigger, bytes("0.80"),
        List.of(), List.of(), List.of(), List.of()));
  }

  private Map<String, String> members(PartitionJournal one) {
    var members = new TreeMap<String, String>();
    for (long n = 1; n <= one.head().commitSeq(); n++) {
      for (var step : one.committed(n).steps()) {
        if (step.trigger().sourceInstance().equals(id("direct"))) {
          members.put("P062", new String(io.gewu.platform.plan.PartitionUpdate.decode(step.source()),
              java.nio.charset.StandardCharsets.UTF_8));
        }
        for (var message : step.downstream()) {
          var event = io.gewu.platform.plan.WorkerPreparationCodec.read(
              io.gewu.platform.plan.PartitionUpdate.decode(message.payload()), PointEvent.class);
          var pump = event.point().assetId().value();
          assertNotEquals("P062", pump);
          if (event.value() == null) members.remove(pump);
          else members.put(pump, event.value());
        }
      }
    }
    return members;
  }

  private void checkGroup(PartitionJournal one, int count, String mean) {
    var members = members(one);
    assertEquals(60 + count, members.size());
    var group = members.entrySet().stream().filter(e -> e.getKey().compareTo("P061") >= 0).toList();
    assertEquals(count, group.size());
    if (count == 39) assertFalse(members.containsKey("P061"));
    else assertEquals(0, new BigDecimal(mean).compareTo(group.stream().map(e -> new BigDecimal(e.getValue()))
        .reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(40))));
    trace.add(Map.of("GB20", count, "meanOrWait", mean == null ? "WAIT" : mean, "at", one.head()));
  }
}
