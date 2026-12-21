package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.application.PartitionCoordinator;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.control.persistence.KafkaPartitionJournal;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.ingress.PointRecovery.Image;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import redis.clients.jedis.*;

/** 独占回环联验。两个 JVM 只共享受控的原检查点、日志绑定、Kafka 和 Redis。 */
public final class PointRecoveryProbe {
  private final Identity worker = new Identity("worker-recovery");
  private final boolean observe = System.getenv("OBSERVATION_PORT") != null;
  private final Identity space = new Identity(observe ? System.getenv("OBSERVATION_SPACE") : "plant-a");
  private final Identity group = new Identity("G1");
  private final Partition key = new Partition(space, new Identity("run-g1"), new Identity("V3"),
      new Identity("mean"), group);
  private final ReadScope scope = new ReadScope(space, Set.of(group));
  private final Path fixtures = Path.of("build-verification/src/test/resources");
  private final List<String> samples = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
  private final PartitionUpdate[] baseline;
  private final String cluster = System.getenv("COMMIT_CLUSTER_ID");
  private final Map<String, Object> settings = Map.of("bootstrap.servers",
      "127.0.0.1:" + Integer.parseInt(System.getenv("COMMIT_KAFKA_PORT")));
  private final String topic = "gewu-projection-" + cluster;
  private final RedisPointStore store;
  private final PointRecovery recovery;
  private final Boundary start;
  private final Path root;
  private final HttpResultSink sink = new HttpResultSink(
      new ResultDelivery.Target(new Identity("A"), new Revision("7")),
      "http://127.0.0.1:" + Integer.parseInt(System.getenv("RECEIPT_PORT")),
      System.getenv("RECEIPT_TOKEN"), Duration.ofSeconds(10));

  private final Access access = new Access() {
    public boolean canRead(Identity id, Partition partition) { return worker.equals(id) && key.equals(partition); }
    public boolean canWrite(Identity id, Permit permit) { return canRead(id, permit.partition()); }
    public Input accepted(Boundary before) {
      int index = Math.toIntExact(before.commitSeq());
      var source = new Identity(observe ? System.getenv("OBSERVATION_SOURCE") : "topic-instance-7");
      var trigger = new ResultDelivery.Trigger(source, 0, 700 + index, new Identity("de"), group);
      return new Input(20 + index, 21 + index, trigger, PackageDigest.ofBytes(samples.get(index).getBytes(UTF_8)));
    }
  };

  private PointRecoveryProbe(UnifiedJedis client, Path root) throws Exception {
    this.root = root;
    store = new RedisPointStore(client);
    var snapshot = Files.readString(observe ? root.resolve("r1.json") : fixtures.resolve("point-contracts/v1/snapshot-1.json"));
    var ref = new SnapshotRef(space, group, new Revision("1"),
        new PackageDigest(observe ? System.getenv("OBSERVATION_DIGEST") :
            "sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    baseline = observe ? PointCommitTest.freeze(ref, snapshot, samples).toArray(PartitionUpdate[]::new) :
        WorkerPreparationCodec.read(Files.readAllBytes(Path.of("worker-service/target/point-updates.json")), PartitionUpdate[].class);
    var router = new PointRouter(List.of(new PointRouter.Selection(snapshot, ref, 15_000)), scope);
    start = new Boundary(key, 0, 20, router.planDigest());
    recovery = new PointRecovery(router, key, store);
  }

  private Journal journal(int partition) throws Exception {
    var id = Uuid.fromString(Files.readString(root.resolve("topic-id")));
    return new KafkaPartitionJournal(settings, new TopicPartition(topic, partition), cluster, id);
  }

  private void seed(boolean trial) throws Exception {
    try (var admin = Admin.create(settings)) {
      assertEquals(cluster, admin.describeCluster().clusterId().get(15, SECONDS));
      var created = admin.createTopics(List.of(new NewTopic(topic, 2, (short) 1)
          .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
      created.all().get(30, SECONDS);
      Files.writeString(root.resolve("topic-id"), created.topicId(topic).get(15, SECONDS).toString());
    }

    assertNull(store.read(key));
    try (var control = new PartitionCoordinator(start, access, journal(0)); var damaged = journal(1)) {
      damaged.recover(entry -> fail("expected empty log"));
      var grant = control.assign(0, start, worker);
      damaged.append(new Entry(grant, null), () -> {});
      var original = recovery.initial(start);
      for (int index = 0; index < 3; index++) {
        var candidate = baseline[index].prepare(grant.permit(), control.head());
        assertEquals(Outcome.COMMITTED, control.submit(worker, candidate).outcome());
        // 故障副本只保存第 1、3 帧。第 3 帧仍然引用真实第 2 帧，不能接到第 1 帧之后。
        if (index != 1) damaged.append(new Entry(null, candidate), () -> {});
        var ready = recovery.restore(control.history(worker, grant.permit()), original);
        assertEquals(List.of(index + 1L), ready.replayed());
        if (index == 0) {
          original = ready.image();
          Files.write(root.resolve("checkpoint.json"), store.read(key));
        } else {
          var sent = control.deliverNext(grant, sink).orElseThrow().progress();
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, sent.state());
          assertEquals(candidate.frame().outbox().get(0), sent.delivery());
        }
      }
      var atThree = store.read(key);
      if (observe) Files.writeString(root.resolve("boundary.json"),
          WorkerPreparationCodec.write(new PointObservation.Origin(grant.permit(), control.head())));
      assertEquals(control.head(), WorkerPreparationCodec.read(atThree, Image.class).checkpoint().at());
      // 试算对照保留三次更新、两次已确认交付，不注入恢复场景的旧镜像。
      if (trial) return;
      var atOne = Files.readAllBytes(root.resolve("checkpoint.json"));
      assertThrows(IllegalStateException.class, () -> store.replace(key, atOne, atOne));
      assertArrayEquals(atThree, store.read(key));
      store.replace(key, atThree, atOne);
      assertArrayEquals(atOne, store.read(key));
    }
  }

  private void restart(PointObservation view) throws Exception {
    var evidence = new LinkedHashMap<String, Object>();
    var original = Files.readAllBytes(root.resolve("checkpoint.json"));
    var base = WorkerPreparationCodec.read(original, Image.class);
    assertArrayEquals(original, store.read(key));
    assertEquals(1, base.checkpoint().at().commitSeq());
    evidence.put("cluster", cluster);
    evidence.put("topicId", Files.readString(root.resolve("topic-id")));
    evidence.put("checkpoint", base);

    var failure = assertThrows(PartitionHistory.Paused.class, () -> new PartitionCoordinator(start, access, journal(1)));
    assertEquals(new PartitionHistory.Pause(key, 2, 2, "PARTITION_REPLAY_GAP"), failure.detail());
    assertArrayEquals(original, store.read(key));
    evidence.put("damagedLog", Map.of("pause", failure.detail(), "redisUnchanged", true));
    if (observe) view.pause(failure.detail(), base.checkpoint().at());

    try (var control = new PartitionCoordinator(start, access, journal(0))) {
      var permit = control.owner().permit();
      var history = control.history(worker, permit);
      assertEquals(3, history.head().commitSeq());
      var ready = recovery.restore(history, base);
      assertEquals(List.of(2L, 3L), ready.replayed());
      var restored = WorkerPreparationCodec.read(store.read(key), Image.class);
      assertEquals(ready.image(), restored);
      assertEquals(history.head(), restored.checkpoint().at());
      var latest = restored.snapshot().state().latest();
      assertEquals(List.of(new Identity("P101"), new Identity("P102")), latest.stream().map(PointGroup.Sample::asset).toList());
      assertEquals(List.of(20.0, 40.0), latest.stream().map(PointGroup.Sample::value).toList());
      evidence.put("replayed", ready.replayed());
      evidence.put("restored", restored);
      assertTrue(control.deliverNext(control.owner(), sink).isEmpty());

      var targets = List.of(new ResultDelivery.Target(new Identity("A"), new Revision("7")));
      var fourth = ready.prepare(scope, 0, 703, samples.get(3), targets);
      assertEquals(baseline[3], fourth.update());
      var reply = control.submit(worker, fourth);
      assertEquals(Outcome.COMMITTED, reply.outcome());
      assertEquals(reply, control.submit(worker, fourth));
      assertEquals(4, control.head().commitSeq());
    }

    // 从重新打开的已提交日志读取责任，绝不以候选直接派发。
    try (var control = new PartitionCoordinator(start, access, journal(0))) {
      var permit = control.owner().permit();
      var history = control.history(worker, permit);
      var finalState = recovery.restore(history, base);
      assertEquals(List.of(4L), finalState.replayed());
      assertTrue(recovery.restore(history, base).replayed().isEmpty());
      assertEquals(24, control.head().nextPosition());
      var last = control.committed(4);
      var output = last.update().outputs().get(0);
      var payload = PartitionUpdate.decode(output.payload());
      assertEquals(new PointCommit.Mean("G1", 35), WorkerPreparationCodec.read(payload, PointCommit.Mean.class));
      var delivery = output.delivery();
      var progress = control.deliverNext(control.owner(), sink).orElseThrow().progress();
      if (observe) {
        assertEquals(ResultDelivery.State.UNKNOWN, progress.state());
        view.lost(control.owner().permit(), control.head(), progress, sink);
        // 浏览器只能 GET。协调器按日志中的原尝试独立查证，并负责持久化确认。
        progress = control.deliverNext(control.owner(), sink).orElseThrow().progress();
        assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
        view.acknowledged(progress);
      }
      assertEquals(delivery, progress.delivery());
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
      assertEquals(1L, progress.attemptNo());
      var attempt = new ResultDelivery.Attempt(delivery.target(), delivery.effectId(),
          delivery.payloadDigest(), progress.attemptNo());
      evidence.put("next", control.head());
      evidence.put("orderedEffects", List.of(2L, 3L, 4L).stream()
          .map(seq -> control.committed(seq).frame().outbox().get(0).effectId().value()).toList());
      evidence.put("outputId", delivery.result().outputId().value());
      evidence.put("effectId", delivery.effectId().value());
      evidence.put("attemptId", attempt.attemptId().value());
      evidence.put("receiptId", progress.receiptId().value());
      evidence.put("payload", new String(payload, UTF_8));
      evidence.put("payloadDigest", delivery.payloadDigest().value());
    }

    try (var control = new PartitionCoordinator(start, access, journal(0))) {
      assertEquals(evidence.get("next"), control.head());
      var saved = control.delivery(new Identity((String) evidence.get("effectId"))).progress();
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, saved.state());
      assertEquals(evidence.get("receiptId"), saved.receiptId().value());
      assertTrue(control.deliverNext(control.owner(), sink).isEmpty());
      Files.writeString(root.resolve("projection.json"), WorkerPreparationCodec.write(evidence));
    }
  }

  /** 独立重读正式分区日志及 Redis。禁止恢复、投影修补或重新交付掩盖差异。 */
  private void audit() throws Exception {
    try (var control = new PartitionCoordinator(start, access, journal(0))) {
      var bytes = store.read(key);
      var image = WorkerPreparationCodec.read(bytes, Image.class);
      assertEquals(control.head(), image.checkpoint().at());
      assertEquals(3, control.head().commitSeq());
      assertEquals(23, control.head().nextPosition());
      assertEquals(Map.of(0, 702L), image.snapshot().offsets());
      var deliveries = new ArrayList<ResultDelivery.Progress>();
      for (long seq = 1; seq <= 3; seq++) {
        var candidate = control.committed(seq);
        assertEquals(baseline[(int) seq - 1], candidate.update());
        for (var item : candidate.frame().outbox()) {
          var progress = control.delivery(item.effectId()).progress();
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
          deliveries.add(progress);
        }
      }
      assertEquals(2, deliveries.size());
      Files.writeString(root.resolve("audit.json"), WorkerPreparationCodec.write(Map.of(
          "head", control.head(), "state", image.snapshot(), "redisDigest", PackageDigest.ofBytes(bytes),
          "deliveries", deliveries)));
    }
  }

  public static void main(String[] args) throws Exception {
    var endpoint = new HostAndPort("127.0.0.1", Integer.parseInt(System.getenv("PROJECTION_REDIS_PORT")));
    var config = DefaultJedisClientConfig.builder().password(System.getenv("PROJECTION_REDIS_PASSWORD")).build();
    try (var client = new UnifiedJedis(endpoint, config)) {
      var probe = new PointRecoveryProbe(client, Path.of(args[1]));
      if ("seed".equals(args[0])) probe.seed(false);
      else if ("trial-seed".equals(args[0])) probe.seed(true);
      else if ("audit".equals(args[0])) probe.audit();
      else try (var view = probe.observe ? new PointObservation(probe.root) : null) {
        probe.restart(view);
      }
    }
  }
}
