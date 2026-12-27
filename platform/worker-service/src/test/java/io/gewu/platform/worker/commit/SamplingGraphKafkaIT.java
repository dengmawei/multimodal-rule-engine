package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 独占回环 Kafka。使用真实输入主题、逐阶段计算及接管日志，只有许可、目录和接收时钟由夹具提供。 */
class SamplingGraphKafkaIT {
  private static final JsonMapper JSON = new JsonMapper();
  private static final Capacity CAP = new Capacity(16, 1 << 20);
  private static final Limits LIMITS = new Limits(2, 2, 4, 12, CAP, CAP, CAP, Duration.ofMillis(20), true);

  @Test void committedGraphs(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka(); var redis = new ProjectionRedis()) {
      kafka.start();
      redis.start();
      for (var run : List.of("pressure", "temperature", "replacement")) {
        var input = kafka.newLog().log().topic();
        Identity origin;
        try (var admin = Admin.create(kafka.settings())) { origin = KafkaPointReader.sourceIdentity(admin, input); }
        try (var graph = new SamplingGraphFixture(root, origin, run, run.equals("temperature"), run.equals("replacement"))) {
          new Scenario(kafka, graph, input, run, redis).verify();
          Files.write(Path.of("target/graph-" + run + ".txt"), graph.trace);
        }
      }
    }
  }

  private static final class Scenario {
    final SchedulerKafka kafka;
    final ProjectionRedis redis;
    final SamplingGraphFixture graph;
    final String topic;
    final String run;
    final Subscription subscription;
    final Map<Partition, KafkaBatchLog.Binding> logs = new HashMap<>();
    final Map<Partition, PartitionBatch> retained = new ConcurrentHashMap<>();
    final Map<Partition, PartitionSnapshot> checkpoints = new HashMap<>();
    final List<Long> times = new ArrayList<>();
    final List<PartitionJournal> opened = new ArrayList<>();
    final Map<Partition, PartitionJournal> stages = new LinkedHashMap<>();
    final Map<Partition, StageInbox> inboxes = new LinkedHashMap<>();
    final Map<String, List<Double>> actual = new HashMap<>();
    final Set<Identity> effects = new HashSet<>();
    int epoch;
    int read;
    long now;

    Scenario(SchedulerKafka kafka, SamplingGraphFixture graph, String topic, String run, ProjectionRedis redis) {
      this.redis = redis;
      this.kafka = kafka;
      this.graph = graph;
      this.topic = topic;
      this.run = run;
      var stream = graph.assets.content().streams().iterator().next();
      var points = stream.fields().stream().map(f -> f.pointCode()).toList();
      var branches = graph.assets.content().members().keySet().stream().map(asset -> new IngressBranch(stream.ref(),
          asset, asset, RuntimeWindow.Policy.TIMELY, RuntimeWindow.ProgressSource.NONE, 0, 15000,
          List.of(new IngressBranch.Input(new IngressBranch.Lane(0, id("device." + asset.value())), points)))).toList();
      subscription = Subscription.timed(new Key(stream, graph.assets.ref().contentDigest(), id("live")),
          graph.partition("ingress"), Map.of(0, 0L), id("source"), branches);
    }

    void verify() throws Exception {
      try (var writer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
        if (run.equals("temperature")) {
          send(writer, "D1", 0, Map.of("temp", 10d));
          send(writer, "D2", 0, Map.of("temp", 40d));
          send(writer, "D1", 5000, Map.of("temp", 20d));
          send(writer, "D1", 9000, Map.of("temp", 30d));
        } else {
          send(writer, "P101", 1000, Map.of("inlet", .50, "outlet", 1.20));
          if (run.equals("pressure")) {
            send(writer, "P101", 3000, Map.of("inlet", .55, "outlet", 1.35));
            send(writer, "P101", 4000, Map.of("inlet", .60, "outlet", 1.35));
            send(writer, "P101", 6000, Map.of("inlet", .60, "outlet", 1.35));
            send(writer, "P101", 8000, Map.of("inlet", .65, "outlet", 1.50));
          }
        }
      }
      epoch = 1;
      session(run.equals("pressure") ? 3 : 1, 5000);
      epoch = 2;
      session(times.size(), 10000);
      assertEquals(switch (run) {
        case "temperature" -> List.of(25d, 30d, 35d);
        case "replacement" -> List.of(12.34);
        default -> List.of(.70, .80, .75, .75, .85);
      }, actual.get("each"));
      if (run.equals("pressure")) {
        assertEquals(List.of(.70, .80, .75, .85), actual.get("change"));
        assertEquals(List.of(.75, .85), actual.get("period"));
      }
      graph.trace.add("verified=" + new TreeMap<>(actual) + " uniqueEffects=" + effects.size());
    }

    void send(KafkaProducer<String, String> writer, String asset, long time, Map<String, Double> fields) throws Exception {
      var raw = JSON.writeValueAsString(Map.of("deviceId", "device." + asset, "timestamp", time,
          "properties", new TreeMap<>(fields)));
      var offset = writer.send(new ProducerRecord<>(topic, 0, null, raw)).get(15, SECONDS).offset();
      assertEquals(times.size(), offset);
      graph.trace.add("source offset=" + offset + " " + raw);
      times.add(time);
    }

    Permit permit(Partition p) { return new Permit(p, epoch, id("writer-" + epoch)); }
    void retain(PartitionBatch batch) { retained.put(batch.writer().partition(), batch); }

    PartitionJournal open(Boundary start, Identity version, Access access, boolean fault) throws Exception {
      var id = start.partition();
      if (epoch == 1) logs.put(id, kafka.newLog());
      PartitionJournal journal;
      if (fault) {
        var delegate = kafka.newFaultLog(logs.get(id));
        journal = new PartitionJournal(start, version, permit(id), access, new Log() {
          @Override public void fenceAndReplay(Consumer<Entry> read) { delegate.fenceAndReplay(read); }
          @Override public void append(Entry entry, Runnable recheck) {
            delegate.append(entry, recheck);
            if (entry.batch() != null && entry.batch().steps().get(0).kind() == Kind.TIMER)
              throw new IllegalStateException("INJECTED_AFTER_COMMIT");
          }
          @Override public void close() { delegate.close(); }
        });
      } else {
        journal = KafkaBatchLog.open(kafka.settings(), logs.get(id), start, version, permit(id), access);
      }
      opened.add(journal);
      var last = retained.get(id);
      if (last != null) {
        assertEquals(Outcome.COMMITTED, journal.lookup(last.reference()).outcome());
        graph.trace.add("lookup " + id.stageId().value() + " COMMITTED seq=" + last.reference().result().commitSeq()
            + " attempt=" + last.attemptId().value());
      }
      return journal;
    }

    void session(int limit, long through) throws Exception {
      var access = new Access() {
        @Override public void requireWriter(Permit owner) { assertEquals(epoch, owner.ownerEpoch()); }
        @Override public void requireAccepted(PartitionBatch batch) {}
      };
      var clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
      };
      var io = java.util.concurrent.Executors.newFixedThreadPool(2);
      var mirror = new SamplingStage.Projection(new RedisPartitionMirror(redis.client), io, 3);
      try (var worker = graph.open(epoch);
           var pool = new PartitionScheduler<SamplingStage.State>(LIMITS, graph.routes);
           var reader = new SharedKafkaReader(kafka.settings(), topic, subscription.key(), 8192,
               (offset, digest, type, timestamp) -> now)) {
        var input = open(subscription.start(), subscription.version(), access, false);
        var ingress = new IngressRun(subscription, graph.routes, (s, p) -> {}, permit(subscription.ingress()),
            input, (s, p, c) -> fail(), clock);
        assertEquals(read, ingress.next().get(0).longValue());
        while (read < limit) {
          now = times.get(read);
          var request = ingress.request(0);
          var record = reader.poll(request, Duration.ofSeconds(15)).orElseThrow();
          assertTrue(request.commit(record, this::retain));
          assertFalse(request.commit(record, ignored -> fail("重复接管")));
          read++;
        }
        for (var stage : worker.stages()) {
          var p = stage.permit().partition();
          if (stage.role() == ExecutionPlan.Role.SOURCE) stage.connect(ingress, graph.assets);
          else {
            var inboxId = graph.partition("inbox-" + p.stageId().value());
            var base = StageInbox.start(graph.routes, p, inboxId);
            var log = open(base, StageInbox.VERSION, access, false);
            var sources = graph.routes.sources(p).stream().map(s -> new StageInbox.Upstream(permit(s), stages.get(s))).toList();
            var inbox = new StageInbox(graph.routes, p, permit(inboxId), log, sources, () -> {},
                Optional.ofNullable(retained.get(inboxId)));
            inboxes.put(p, inbox);
            stage.connect(inbox);
          }
          boolean fault = epoch == 1 && p.stageId().equals(id("period"));
          var journal = open(stage.start(), SamplingGraph.VERSION, stage, fault);
          stages.put(p, journal);
          var checkpoint = checkpoints.getOrDefault(p, PartitionSnapshot.initial(journal));
          var original = Optional.ofNullable(retained.get(p)).map(PartitionBatch::reference);
          var quota = new Quota(2, 2, 1);
          if (epoch == 2 && p.stageId().equals(id("join"))) {
            var bad = checkpoint.bytes();
            bad[0] ^= 1;
            assertThrows(PartitionHistory.Paused.class, () -> stage.register(pool, quota, journal,
                checkpoint.checkpoint(), bad, original, this::retain, mirror));
          }
          var projection = stage.register(pool, quota, journal, checkpoint.checkpoint(), checkpoint.bytes(),
              original, this::retain, mirror);
          assertNull(projection.status().failure());
          var inbox = inboxes.get(p);
          if (inbox != null) for (var upstream : graph.routes.sources(p))
            while (inbox.advance(upstream, this::retain) != StageInbox.Progress.EMPTY) { /* 排空本轮有限输入 */ }

          drain(pool, stage, through, fault);
          if (fault) continue;
          await().atMost(15, SECONDS).until(() -> journal.head().equals(projection.status().applied()));
          assertNull(projection.status().failure());
          var snapshot = projection.checkpoint();
          var redisKey = RedisPartitionMirror.key(p);
          var saved = redis.client.hgetAll(redisKey);
          assertEquals(snapshot.cells().size() + 1, saved.size());
          for (var cell : snapshot.cells()) assertEquals(cell.replacement(), saved.get(RedisPartitionMirror.field(cell)));
          if (p.stageId().equals(id("join"))) {
            assertEquals(1, redis.client.del(redisKey));
            projection.refresh();
            assertNull(projection.status().failure());
            assertEquals(saved, redis.client.hgetAll(redisKey));
            graph.trace.add("join Redis rebuilt epoch=" + epoch + " cells=" + snapshot.cells().size()
                + " at=" + snapshot.at().commitSeq() + " checkpoint=" + snapshot.checkpoint().snapshotDigest().value());
          }
          checkpoints.put(p, snapshot);
          assertEquals(journal.head(), pool.status(stage.permit()).head());
          if (epoch == 2) verifyHistory(p, journal);
        }
      } finally {
        io.shutdown();
        assertTrue(io.awaitTermination(15, SECONDS));
        Collections.reverse(opened);
        opened.forEach(PartitionJournal::close);
        opened.clear();
        stages.clear();
        inboxes.clear();
      }
    }

    void drain(PartitionScheduler<SamplingStage.State> pool, SamplingStage stage, long through, boolean fault) {
      var permit = stage.permit();
      for (int count = 0; count < 20; count++) {
        var offered = stage.advance(through);
        if (offered.isEmpty()) {
          assertFalse(fault);
          return;
        }
        assertEquals(Admission.ACCEPTED, offered.get());
        await().pollInterval(Duration.ofMillis(10)).atMost(30, SECONDS).until(() ->
            Set.of(Phase.IDLE, Phase.FAILED, Phase.UNKNOWN).contains(pool.status(permit).phase()));
        var status = pool.status(permit);
        if (fault && status.phase() == Phase.UNKNOWN) {
          assertInstanceOf(PartitionJournal.Uncertain.class, status.failure());
          assertEquals("INJECTED_AFTER_COMMIT", status.failure().getCause().getMessage());
          assertEquals(Admission.STOPPED, stage.advance(through).orElseThrow());
          assertEquals(3, status.head().nextPosition());
          graph.trace.add("period UNKNOWN before install next=3 STOPPED attempt=" + status.pending().attemptId().value());
          return;
        }
        if (status.failure() != null) throw new AssertionError(permit.toString(), status.failure());
        assertEquals(Phase.IDLE, status.phase());
      }
      fail("未能排空");
    }

    void verifyHistory(Partition id, PartitionJournal journal) {
      var name = id.stageId().value();
      for (long i = 1; i <= journal.head().commitSeq(); i++) {
        var batch = journal.committed(i);
        graph.routes.requireRoutes(batch);
        for (var step : batch.steps()) {
          if (name.equals("source")) assertEquals(1, step.downstream().size());
          var callbacks = new LinkedHashSet<String>();
          for (var delivery : step.downstream()) {
            var message = JSON.readTree(PartitionUpdate.decode(delivery.payload()));
            for (var row : message.get("rows")) {
              var event = new io.gewu.platform.json.EventRecordJsonCodec().decode(row.get("event").asString());
              callbacks.add(name + "." + row.at("/port/portId/value").asString() + "/" + event.recordKind()
                  + "@" + event.eventTime().instant().toEpochMilli() + "/" + event.eventId().value());
            }
          }
          if (name.equals("source")) assertEquals(run.equals("temperature") ? 1 : 2, callbacks.size());
          var detail = new ArrayList<String>();
          for (var output : step.deliveries()) {
            var delivery = output.delivery();
            assertTrue(effects.add(delivery.effectId()));
            var body = JSON.readTree(PartitionUpdate.decode(output.payload()));
            var value = body.get("fields").get("value").doubleValue();
            actual.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            detail.add(value + "/" + delivery.effectId().value());
          }
          graph.trace.add(name + " epoch=" + batch.writer().ownerEpoch() + " seq=" + i + " " + step.kind()
              + " key=" + step.trigger().groupId().value() + " offset=" + step.trigger().offset()
              + " next=" + step.nextPosition() + " states=" + step.changes().size()
              + " handoff=" + step.downstream().size() + " emitted=" + callbacks + " out=" + detail
              + " commit=" + batch.reference().result().frameDigest().value());
        }
      }
      if (name.equals("source") || name.equals("join")) assertEquals(times.size(), journal.head().nextPosition());
    }
  }
}
