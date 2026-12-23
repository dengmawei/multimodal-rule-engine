package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.control.persistence.KafkaPartitionJournal;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.worker.commit.PartitionBatch.Step;
import io.gewu.platform.worker.ingress.RedisPointStore;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.TopicPartition;
import redis.clients.jedis.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 回放已提交的压差责任。只在联验进程内连接 Worker、控制服务和独立接收端。 */
public final class PressureDeliveryProbe {
  private static final Partition PART = new Partition(id("field-test"), id("field-run"), id("v1"), id("publish"), id("p0"));
  private static final Identity WORKER = id("joint-replay");
  private static final Boundary START = new Boundary(PART, 0, 0, PackageDigest.ofBytes(new byte[0]));
  private static final List<String> TARGETS = List.of("joint-each", "joint-change", "joint-period", "joint-fresh");
  private final Map<Target, PartitionDelivery.Sink> sinks = new LinkedHashMap<>();
  private final List<PartitionUpdate> updates = new ArrayList<>();
  private final List<String> trace = new ArrayList<>(List.of("phase,each,change,period,fresh"));
  private final Map<String, Object> evidence = new LinkedHashMap<>();
  private final Path root;

  private static Identity id(String value) { return new Identity(value); }

  private final PartitionCoordinator.Access access = new PartitionCoordinator.Access() {
    public boolean canRead(Identity worker, Partition partition) {
      return WORKER.equals(worker) && PART.equals(partition);
    }

    public boolean canWrite(Identity worker, Permit permit) { return canRead(worker, permit.partition()); }

    public Input accepted(Boundary before) { return updates.get(Math.toIntExact(before.commitSeq())).input(); }
  };

  public PressureDeliveryProbe(Path root, Path config) throws Exception {
    this.root = root;
    for (var name : TARGETS) {
      var properties = new Properties();
      try (var reader = Files.newBufferedReader(config.resolve(name + ".properties"))) {
        properties.load(reader);
      }
      var target = new Target(id(name), new Revision("7"));
      var origin = "http://127.0.0.1:" + Integer.parseInt(properties.getProperty("port"));
      sinks.put(target, new HttpResultSink(target, origin, properties.getProperty("token"), Duration.ofSeconds(4)));
    }
  }

  private void backlog(String phase, PartitionCoordinator control, int... expected) {
    var row = new StringJoiner(",").add(phase);
    for (int i = 0; i < TARGETS.size(); i++) {
      var name = TARGETS.get(i);
      int count = control.outstanding(id(name));
      assertEquals(expected[i], count, name);
      row.add(Integer.toString(count));
    }
    trace.add(row.toString());
  }

  private UnifiedJedis connect() {
    var host = new HostAndPort("127.0.0.1", Integer.parseInt(System.getenv("PROJECTION_REDIS_PORT")));
    var config = DefaultJedisClientConfig.builder().password(System.getenv("PROJECTION_REDIS_PASSWORD")).build();
    return new UnifiedJedis(host, config);
  }

  // 夹具提供虚拟点路由，只验证存储的逐次替换、过期前驱拒写和重连读回。
  private void project(Step[] steps) throws Exception {
    var key = new Partition(PART.spaceId(), PART.runScope(), PART.version(),
        id("projection-" + UUID.randomUUID()), id("joint-point"));
    byte[] current = null;
    var records = new ArrayList<String>();
    try (var redis = connect()) {
      var store = new RedisPointStore(redis);
      assertNull(store.read(key));
      for (var step : steps) {
        for (var point : step.points()) {
          assertEquals(key.partitionId(), point.point());
          assertEquals(id("7"), point.binding());
          var next = PartitionUpdate.decode(point.payload());
          store.replace(key, current, next);
          current = store.read(key);
          assertArrayEquals(next, current);
          records.add(new String(current, UTF_8));
        }
      }
      assertEquals(5, records.size());
      assertThrows(IllegalStateException.class, () ->
          store.replace(key, records.get(0).getBytes(UTF_8), records.get(1).getBytes(UTF_8)));
    }

    try (var redis = connect()) {
      var restored = new RedisPointStore(redis).read(key);
      assertArrayEquals(current, restored);
      Files.write(root.resolve("redis-latest.json"), restored);
    }
    Files.write(root.resolve("redis-readback.jsonl"), records);
    evidence.put("redisPartition", key);
  }

  private Supplier<PartitionCoordinator> journal(int port, String cluster) throws Exception {
    var settings = Map.<String, Object>of("bootstrap.servers", "127.0.0.1:" + port);
    var topic = "gewu-receipts-" + UUID.randomUUID();
    try (var admin = Admin.create(settings)) {
      assertEquals(cluster, admin.describeCluster().clusterId().get(20, SECONDS));
      var created = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
          .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
      created.all().get(30, SECONDS);
      var topicId = created.topicId(topic).get(20, SECONDS);
      evidence.put("cluster", cluster);
      evidence.put("topic", topic);
      evidence.put("topicId", topicId.toString());
      return () -> new PartitionCoordinator(START, access,
          new KafkaPartitionJournal(settings, new TopicPartition(topic, 0), cluster, topicId));
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(75, SECONDS), "交付等待超时");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  // 变化目标丢回执期间继续调度其余三个目标。单线程轮在首项预留后暂缓出网，验证满载行为。
  private void drainOthers(PartitionCoordinator control, int workers) throws Exception {
    boolean saturated = workers == 1;
    var reserved = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var firstWave = new CountDownLatch(saturated ? 2 : 3);
    var deferred = new CountDownLatch(1);
    var failures = new ConcurrentLinkedQueue<Throwable>();
    var scheduled = new CopyOnWriteArrayList<String>();
    var names = List.of("joint-each", "joint-period", "joint-fresh");
    var pump = new PointDelivery(System::nanoTime, workers, 1);
    var work = new ArrayList<PointDelivery.Work>();
    for (var name : names) {
      var key = new PointDelivery.Key("field-run", id(name));
      var done = saturated && name.equals("joint-fresh") ? deferred : firstWave;
      work.add(new PointDelivery.Work(key, () -> {
        scheduled.add(name);
        try {
          pump.drain(key, List.of(control), sinks, 8, () -> {}, () -> {
            if (saturated && name.equals("joint-each")) {
              reserved.countDown();
              await(resume);
            }
          });
        } catch (Throwable failure) {
          failures.add(failure);
        } finally {
          done.countDown();
        }
      }));
    }

    try (pump) {
      try {
        pump.schedule(work);
        if (saturated) {
          await(reserved);
          assertEquals(List.of("joint-each"), scheduled);
          backlog("saturated_1_active_1_queued", control, 5, 3, 3, 2);
          for (var name : names) assertFalse(Files.exists(root.resolve(name + "/put-requests.log")));
        }
      } finally {
        resume.countDown();
      }
      await(firstWave);
      if (!failures.isEmpty()) throw new AssertionError(failures.peek());
      if (saturated) {
        assertEquals(names.subList(0, 2), scheduled);
        backlog("deferred_no_put", control, 0, 3, 0, 2);
        assertFalse(Files.exists(root.resolve("joint-fresh/put-requests.log")));
        pump.schedule(List.of(work.get(2)));
        await(deferred);
        if (!failures.isEmpty()) throw new AssertionError(failures.peek());
        assertEquals(names, scheduled);
        evidence.put("scheduled", List.copyOf(scheduled));
      }
    }
  }

  // 分开核对 PUT 次数、实际生效顺序、接收原文和控制面在重开日志后仍能读到的回执。
  private void verifyReceipts(PartitionCoordinator control, Identity lost) throws Exception {
    var receipts = new ArrayList<>(List.of("target,effectId,attemptId,receiptId,payloadDigest"));
    for (var sink : sinks.values()) {
      assertTrue(control.deliverNext(control.owner(), sink).isEmpty());
      String name = sink.target().targetId().value();
      var dir = root.resolve(name);
      var applied = new ArrayList<String>();
      var puts = new ArrayList<String>();
      for (var update : updates) {
        for (var row : update.outputs()) {
          var delivery = row.delivery();
          if (!delivery.target().equals(sink.target())) continue;
          var status = control.delivery(delivery.effectId()).progress();
          assertEquals(State.ACKNOWLEDGED, status.state());
          assertEquals(1, status.attemptNo());
          assertEquals(delivery, status.delivery());
          var attempt = new Attempt(delivery.target(), delivery.effectId(), delivery.payloadDigest(), status.attemptNo());
          var effect = delivery.effectId().value();
          assertArrayEquals(PartitionUpdate.decode(row.payload()), Files.readAllBytes(dir.resolve(effect + ".effect")));
          applied.add(effect);
          puts.add(effect + " " + attempt.attemptId().value());
          receipts.add(String.join(",", name, effect, attempt.attemptId().value(),
              status.receiptId().value(), delivery.payloadDigest().value()));
        }
      }
      assertEquals(applied, Files.readAllLines(dir.resolve("applied.log")));
      assertEquals(puts, Files.readAllLines(dir.resolve("put-requests.log")));
    }
    assertEquals(Collections.nCopies(3, lost.value()), Files.readAllLines(root.resolve("joint-change/lookup-requests.log")));
    assertEquals(Collections.nCopies(2, lost.value()), Files.readAllLines(root.resolve("joint-change/blocked.log")));
    Files.write(root.resolve("receipts.csv"), receipts);
  }

  public void execute(int port, String cluster, int workers) throws Exception {
    assertTrue(workers == 1 || workers == 2);
    var input = Files.readAllBytes(root.resolve("steps.json"));
    var steps = WorkerPreparationCodec.read(input, Step[].class);
    assertEquals(13, steps.length);
    evidence.put("steps", PackageDigest.ofBytes(input));

    // 控制服务旧帧要求位置递增。仅在独立回放日志中按步骤编号，保留定时触发、绑定和原文。
    for (var step : steps) {
      int index = updates.size();
      var frame = new Input(index, index + 1, step.trigger(), PackageDigest.ofBytes(PartitionUpdate.decode(step.source())));
      var delta = PartitionUpdate.encode(WorkerPreparationCodec.write(step).getBytes(UTF_8));
      updates.add(new PartitionUpdate(frame, step.source(), delta, step.deliveries()));
    }
    assertEquals(14, updates.stream().mapToInt(update -> update.outputs().size()).sum());

    var open = journal(port, cluster);
    var change = sinks.get(new Target(id("joint-change"), new Revision("7")));
    PartitionDelivery.Status lost;
    try (var control = open.get()) {
      var grant = control.assign(0, START, WORKER);
      for (var update : updates) {
        var candidate = update.prepare(grant.permit(), control.head());
        assertEquals(Outcome.COMMITTED, control.submit(WORKER, candidate).outcome());
      }
      backlog("queued", control, 5, 4, 3, 2);
      assertEquals(State.ACKNOWLEDGED, control.deliverNext(grant, change).orElseThrow().progress().state());
      lost = control.deliverNext(grant, change).orElseThrow();
      assertEquals(State.UNKNOWN, lost.progress().state());
      assertEquals(lost.progress().attempt().effectId().value(), Files.readString(root.resolve("joint-change/lost-receipt")));
      assertEquals(lost, control.deliverNext(grant, change).orElseThrow());
      evidence.put("unknown", lost.progress());
      backlog("second_receipt_lost", control, 5, 3, 3, 2);

      project(steps);
      drainOthers(control, workers);
      backlog("others_drained", control, 0, 3, 0, 0);
      assertEquals(2, Files.readAllLines(root.resolve("joint-change/put-requests.log")).size());
      assertEquals(lost, control.pending(id("joint-change")));
    }

    // 写入已生效但回执丢失。重开后只能查原尝试，连续两次查证受阻后才恢复目标查询。
    var effect = lost.progress().attempt().effectId();
    try (var control = open.get()) {
      assertEquals(lost, control.delivery(effect));
      assertEquals(lost, control.deliverNext(control.owner(), change).orElseThrow());
      backlog("reopened_blocked", control, 0, 3, 0, 0);
      Files.createFile(root.resolve("joint-change/lookup-resumed"));
      var ack = control.deliverNext(control.owner(), change).orElseThrow().progress();
      assertEquals(State.ACKNOWLEDGED, ack.state());
      assertEquals(1, ack.attemptNo());
      assertEquals(lost.progress().delivery(), ack.delivery());
      evidence.put("confirmed", ack);
      backlog("confirmed_by_get", control, 0, 2, 0, 0);
      for (int i = 0; i < 2; i++) {
        assertEquals(State.ACKNOWLEDGED, control.deliverNext(control.owner(), change).orElseThrow().progress().state());
      }
      backlog("drained", control, 0, 0, 0, 0);
    }

    try (var control = open.get()) {
      assertEquals(13, control.head().commitSeq());
      backlog("reopened_confirmed", control, 0, 0, 0, 0);
      verifyReceipts(control, effect);
    }
    Files.write(root.resolve("backlog.csv"), trace);
    Files.writeString(root.resolve("evidence.json"), WorkerPreparationCodec.write(evidence));
  }
}
