package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 只向本次独占的回环实例新建主题。四个独立会话共享同一份冻结输入与真实来源位置。 */
class KafkaPointReaderIT {
  private static final Identity SPACE = new Identity("plant-a");
  private static final Identity G1 = new Identity("G1");
  private static final Identity G2 = new Identity("G2");
  static final ReadScope SCOPE = new ReadScope(SPACE, Set.of(G1, G2));
  static final Map<Integer, Long> STARTS = Map.of(0, 0L, 1, 0L, 2, 0L);
  private static final Path FIXTURES = Path.of("../build-verification/src/test/resources");
  private static final Duration POLL = Duration.ofMillis(250);
  private final String topic = "gewu-point-" + UUID.randomUUID();

  static Map<String, Object> settings() {
    int port = Integer.parseInt(System.getenv("POINT_KAFKA_PORT"));
    assertTrue(port > 0 && port <= 65535);
    return Map.of("bootstrap.servers", "127.0.0.1:" + port);
  }

  private Identity createTopic(Admin admin) throws Exception {
    var cluster = Objects.requireNonNull(System.getenv("POINT_CLUSTER_ID"));
    assertEquals(cluster, admin.describeCluster().clusterId().get(15, SECONDS));
    var created = admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1)));
    created.all().get(30, SECONDS);
    return new Identity("kafka." + cluster + "." + created.topicId(topic).get(10, SECONDS));
  }

  static List<PointRouter.Selection> plan(Identity origin) throws Exception {
    var original = new DataStreamJsonCodec().readStream(
        Files.readString(FIXTURES.resolve("point-contracts/v1/stream.json")));
    var ref = original.ref();
    var stream = new DataStreamContract(1, new StreamRef(SPACE, origin, ref.streamId(),
        ref.streamRevision(), ref.parserRevision()), original.fields());
    var template = new TemplatePoint(new Identity("pump.driveTemperature"), new Identity("de"),
        ValueType.Primitive.FLOAT64, "℃");
    var codec = new AssetBindingSnapshotJsonCodec();
    var selections = new ArrayList<PointRouter.Selection>();
    for (var group : List.of(G1, G2)) {
      var bindings = new LinkedHashMap<Identity, Binding>();
      for (int n : List.of(1, group.equals(G1) ? 2 : 3))
        bindings.put(new Identity("P10" + n), new Binding(new Identity("cp" + n + "de"),
            new Identity("D" + n), "properties.de", new Identity("bp10" + n + "de"), new Revision("1")));
      var snapshot = codec.freeze(group, new Revision("1"), stream, template,
          List.copyOf(bindings.keySet()), bindings);
      selections.add(new PointRouter.Selection(codec.write(snapshot), snapshot.ref(), 15_000));
    }
    return List.copyOf(selections);
  }

  private static String extra(int device, int millis, int value) {
    return """
        {"deviceId":"D%d","timestamp":%d,"properties":{"de":%d,"nde":999}}
        """.formatted(device, 1767225600000L + millis, value);
  }

  @Test void frozenRoundSurvivesRestartAndOversizedRecordStopsBeforeTakeover(@TempDir Path root)
      throws Exception {
    var settings = settings();
    var run = new KafkaStageWorker.Run(new Identity("bounded"), root, STARTS, 256);
    try (var admin = Admin.create(settings);
         var producer = new KafkaProducer<>(settings, new ByteArraySerializer(), new ByteArraySerializer())) {
      var plan = plan(createTopic(admin));
      send(producer, 0, 0, extra(1, 0, 10));
      send(producer, 1, 0, extra(2, 1000, 40));
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      KafkaStageWorker.Status waiting;
      try (var worker = new KafkaStageWorker(settings, topic, plan, SCOPE, run, false)) {
        do {
          waiting = worker.advance(SCOPE, POLL, false);
        } while (waiting.output() == null && System.nanoTime() < deadline);
        assertEquals("0/0", position(waiting.output().source()));
        assertEquals(Map.of(0, 1L, 1, 1L, 2, 0L), waiting.ends());
      }

      // 更早的未订阅事件只能进入下一轮。超限报文之后的好报文不能越过它。
      send(producer, 2, 0, extra(4, 10, 80));
      send(producer, 2, 1, extra(3, 2000, 80) + " ".repeat(256));
      send(producer, 2, 2, extra(3, 3000, 81));
      try (var worker = new KafkaStageWorker(settings, topic, plan, SCOPE, run, true)) {
        var recovered = worker.status(SCOPE);
        assertEquals(waiting.output(), recovered.output());
        worker.acknowledge(SCOPE, waiting.pending());
        for (var expected : List.of("1/0", "2/0")) {
          KafkaStageWorker.Status status;
          do {
            status = worker.advance(SCOPE, POLL, true);
          } while (status.output() == null && System.nanoTime() < deadline);
          assertEquals(expected, position(status.output().source()));
          worker.acknowledge(SCOPE, status.pending());
        }
        assertEquals("RECORD_TOO_LARGE", assertThrows(IllegalArgumentException.class, () -> {
          while (System.nanoTime() < deadline) worker.advance(SCOPE, POLL, true);
        }).getMessage());
        assertThrows(IllegalStateException.class, () -> worker.status(SCOPE));
      }
      try (var worker = new KafkaStageWorker(settings, topic, plan, SCOPE, run, true)) {
        assertEquals(Map.of(0, 1L, 1, 1L, 2, 1L), worker.status(SCOPE).next());
        assertEquals(Map.of("G1", 1L), worker.status(SCOPE).mean());
      }
    }
  }

  private void send(KafkaProducer<byte[], byte[]> producer, int partition, long offset, String payload) {
    try {
      var receipt = producer.send(new ProducerRecord<byte[], byte[]>(topic, partition, null,
          payload.getBytes(UTF_8))).get(15, SECONDS);
      assertEquals(partition, receipt.partition());
      assertEquals(offset, receipt.offset());
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  static String position(RecordPosition source) {
    return source.partition() + "/" + source.position();
  }

  private record Trial(int limit, int threads, PackageDigest digest, List<PointRouter.Step> steps,
                       List<List<String>> polls, int replayed) {}

  private Trial exercise(Map<String, Object> settings, List<PointRouter.Selection> plan,
      int limit, int threads, CyclicBarrier caughtUp) throws Exception {
    var pool = Executors.newFixedThreadPool(threads);
    var workers = ConcurrentHashMap.<Thread>newKeySet();
    var session = new PointRouter(plan, SCOPE, task -> pool.execute(() -> {
      workers.add(Thread.currentThread());
      task.run();
    }));
    var config = new HashMap<>(settings);
    config.put("max.poll.records", limit);
    var steps = new ArrayList<PointRouter.Step>();
    var polls = new ArrayList<List<String>>();
    long deadline = System.nanoTime() + SECONDS.toNanos(75);
    try {
      try (var reader = new KafkaPointReader(config, topic, STARTS, session)) {
        assertThrows(SecurityException.class, () -> reader.poll(new ReadScope(SPACE, Set.of(G1)), POLL));
        var idle = new AtomicBoolean();
        reader.run(() -> SCOPE, POLL, () -> steps.size() < 16 && System.nanoTime() < deadline, batch -> {
          assertTrue(batch.fetched().size() <= limit);
          if (!batch.fetched().isEmpty()) {
            polls.add(batch.fetched().stream().map(KafkaPointReaderIT::position).toList());
            if (!idle.get()) assertEquals(Map.of(0, 6L, 1, 3L, 2, 5L), batch.ends());
          }
          if (steps.size() == 14 && batch.ends().isEmpty() && idle.compareAndSet(false, true)) {
            // 全部读到一次空批后才追加。必须由原来四个会话继续计算。
            try { caughtUp.await(30, SECONDS); }
            catch (Exception error) { throw new AssertionError(error); }
          }
          steps.addAll(batch.steps());
        });
        assertTrue(idle.get());
        assertEquals(16, steps.size());
        assertEquals(threads, workers.size());
        assertEquals(16, polls.stream().mapToInt(List::size).sum());
        assertTrue(limit == 1 || polls.stream().anyMatch(batch -> batch.size() > 1));
      }

      // 用新客户端重读同一个来源前缀，保留原计算会话。早期位置也不能再次更新。
      var replay = new ArrayList<PointRouter.Step>();
      try (var reader = new KafkaPointReader(config, topic, STARTS, session)) {
        reader.run(() -> SCOPE, POLL, () -> replay.size() < 16 && System.nanoTime() < deadline,
            batch -> replay.addAll(batch.steps()));
      }
      assertEquals(steps.stream().map(PointRouter.Step::source).toList(),
          replay.stream().map(PointRouter.Step::source).toList());
      assertTrue(replay.stream().allMatch(step -> step.duplicate() && step.groups().isEmpty()));
      return new Trial(limit, threads, session.planDigest(), steps, polls, replay.size());
    } finally {
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(5, SECONDS));
    }
  }

  /** 独立固定触发顺序、等待原因、分母和每次均值，另在四轮之间比较全部成员的原始引用。 */
  static List<String> trace(List<PointRouter.Step> steps, Identity group, Identity partner) {
    var rows = new ArrayList<String>();
    for (var step : steps) {
      assertFalse(step.duplicate());
      for (var result : step.groups()) {
        var sample = result.reading();
        if (!sample.snapshotRef().groupId().equals(group)) continue;
        assertEquals(step.source(), sample.reading().source());
        assertEquals("properties.de", sample.reading().sampleId().subItem());
        assertEquals(rows.size() + 1, result.sequence());
        String outcome;
        if (result.mean().isPresent()) {
          assertEquals(List.of(new Identity("P101"), partner),
              result.members().stream().map(BusinessReading::assetId).toList());
          assertTrue(result.members().stream().allMatch(m -> m.snapshotRef().equals(sample.snapshotRef())));
          assertTrue(result.members().contains(sample));
          assertTrue(result.missing().isEmpty());
          outcome = Double.toString(result.mean().orElseThrow());
        } else {
          assertTrue(result.members().isEmpty());
          assertEquals(List.of(partner), result.missing());
          outcome = "wait-" + partner.value();
        }
        rows.add(result.sequence() + " " + position(step.source()) + " " + outcome);
      }
    }
    return rows;
  }

  @Test void invisiblePositionsAndAppendsDuringMergeDoNotSkipALaterSample() throws Exception {
    var settings = new HashMap<>(settings());
    settings.put("max.poll.records", 1);
    try (var admin = Admin.create(settings);
         var producer = new KafkaProducer<>(settings, new ByteArraySerializer(), new ByteArraySerializer())) {
      var origin = createTopic(admin);
      var wrong = new PointRouter(plan(new Identity("old-topic")), SCOPE);
      var raw = Files.readAllLines(FIXTURES.resolve("group-temperature/v1/readings.jsonl"));
      send(producer, 0, 0, raw.get(0));
      send(producer, 0, 1, raw.get(2));
      send(producer, 0, 2, raw.get(3));
      send(producer, 1, 0, raw.get(1));
      var tx = new HashMap<>(settings);
      tx.put("transactional.id", topic);
      try (var writer = new KafkaProducer<>(tx, new ByteArraySerializer(), new ByteArraySerializer())) {
        writer.initTransactions();
        writer.beginTransaction();
        send(writer, 2, 0, extra(3, 0, 999));
        writer.abortTransaction();
      }
      assertEquals("SOURCE_INSTANCE_CHANGED", assertThrows(IllegalStateException.class,
          () -> new KafkaPointReader(settings, topic, STARTS, wrong)).getMessage());

      var session = new PointRouter(plan(origin), SCOPE);
      var steps = new ArrayList<PointRouter.Step>();
      try (var reader = new KafkaPointReader(settings, topic, STARTS, session)) {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        KafkaPointReader.Batch first;
        do {
          first = reader.poll(SCOPE, POLL);
        } while (first.fetched().isEmpty() && System.nanoTime() < deadline);
        assertEquals(Map.of(0, 3L, 1, 1L, 2, 2L), first.ends());
        assertTrue(first.steps().isEmpty());

        send(producer, 0, 3, raw.get(4));
        send(producer, 2, 2, extra(3, 12000, 80));
        while (steps.size() < 6 && System.nanoTime() < deadline) {
          var batch = reader.poll(SCOPE, POLL);
          if (steps.size() < 4) assertEquals(first.ends(), batch.ends());
          steps.addAll(batch.steps());
        }
        assertEquals(List.of("0/0", "1/0", "0/1", "0/2", "0/3", "2/2"),
            steps.stream().map(s -> position(s.source())).toList());
        assertEquals(55, steps.get(5).groups().get(0).mean().orElseThrow());

        producer.send(new ProducerRecord<byte[], byte[]>(topic, 0, null, new byte[]{(byte) 0xff})).get(10, SECONDS);
        send(producer, 0, 5, raw.get(5));
        var error = assertThrows(IllegalArgumentException.class, () -> {
          while (System.nanoTime() < deadline) reader.poll(SCOPE, POLL);
        });
        assertEquals("INVALID_UTF8", error.getMessage());
        assertEquals("READER_CLOSED", assertThrows(IllegalStateException.class,
            () -> reader.poll(SCOPE, POLL)).getMessage());
      }
    }
  }

  @Test void fixedPlanAcrossPollSizesAndConcurrentGroups() throws Exception {
    var settings = settings();
    try (var admin = Admin.create(settings);
         var producer = new KafkaProducer<>(settings, new ByteArraySerializer(), new ByteArraySerializer())) {
      var origin = createTopic(admin);
      var plan = plan(origin);
      var raw = Files.readAllLines(FIXTURES.resolve("group-temperature/v1/readings.jsonl"));
      // 故意按分区反序写入，包含同毫秒更新、未订阅设备、14999/15000 ms 边界。
      send(producer, 2, 0, extra(3, 0, 80));
      send(producer, 2, 1, extra(3, 7000, 84));
      send(producer, 2, 2, extra(3, 9000, 84));
      send(producer, 2, 3, extra(3, 12000, 88));
      send(producer, 2, 4, extra(3, 16000, 90));
      send(producer, 1, 0, raw.get(1));
      send(producer, 1, 1, extra(4, 6000, 99));
      send(producer, 1, 2, raw.get(7));
      int offset = 0;
      for (int row : List.of(0, 2, 3, 4, 5, 6)) send(producer, 0, offset++, raw.get(row));

      var caughtUp = new CyclicBarrier(4, () -> {
        String same = extra(1, 17000, 32);
        send(producer, 0, 6, same);
        send(producer, 0, 7, same);
      });
      var clients = Executors.newFixedThreadPool(4);
      var trials = new ArrayList<Trial>();
      try {
        var futures = new ArrayList<Future<Trial>>();
        for (int limit : List.of(1, 4))
          for (int threads : List.of(1, 2))
            futures.add(clients.submit(() -> exercise(settings, plan, limit, threads, caughtUp)));
        for (var future : futures) trials.add(future.get(90, SECONDS));
      } finally {
        clients.shutdownNow();
        assertTrue(clients.awaitTermination(15, SECONDS));
      }

      var baseline = trials.get(0);
      for (var trial : trials) {
        assertEquals(baseline.digest(), trial.digest());
        assertEquals(baseline.steps(), trial.steps());
        assertTrue(trial.steps().stream().allMatch(s -> s.source().stream().sourceInstanceId().equals(origin)));
      }
      var g1 = trace(baseline.steps(), G1, new Identity("P102"));
      var g2 = trace(baseline.steps(), G2, new Identity("P103"));
      assertEquals(List.of("1 0/0 wait-P102", "2 1/0 25.0", "3 0/1 30.0", "4 0/2 35.0", "5 0/3 35.0",
          "6 0/4 36.0", "7 0/5 wait-P102", "8 1/2 37.0", "9 0/6 37.0", "10 0/7 37.0"), g1);
      assertEquals(List.of("1 0/0 wait-P103", "2 2/0 45.0", "3 0/1 50.0", "4 2/1 52.0", "5 0/2 57.0",
          "6 2/2 57.0", "7 0/3 57.0", "8 2/3 59.0", "9 0/4 60.0", "10 0/5 60.0", "11 2/4 61.0",
          "12 0/6 61.0", "13 0/7 61.0"), g2);
      assertTrue(baseline.steps().get(4).groups().isEmpty());
      var runs = trials.stream().map(t -> Map.of("maxPollRecords", t.limit(), "threads", t.threads(),
          "polls", t.polls(), "replayedWithoutOutput", t.replayed(),
          "resultsDigest", PlanningFingerprint.of("point-routing-results-v1", List.of(
              trace(t.steps(), G1, new Identity("P102")), trace(t.steps(), G2, new Identity("P103")))).value())).toList();
      var report = Map.of("source", origin.value(), "topic", topic, "planDigest", baseline.digest().value(),
          "snapshots", plan.stream().map(s -> s.reference().contentDigest().value()).toList(),
          "runs", runs, "G1", g1, "G2", g2);
      Files.writeString(Path.of("target/point-routing.json"),
          JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
      StageInterruption.verify(topic, origin, baseline.steps());
    }
  }
}
