package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.TemperatureWorker.*;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 授权、保管和停机时机由测试宿主提供。输入、两个事务日志、镜像、算子和目标均执行实际 I/O。 */
class TemperatureWorkerIT implements Host {
  @TempDir Path root;
  private TemperatureFixture fixture;
  private Grant current;
  private HttpDelivery.Route route;
  private Map<String, Object> settings;
  private RedisPartitionMirror mirror;
  private volatile boolean deny;
  private volatile boolean stopBeforeSubmit;
  private boolean wrongPackage;
  private final List<String> trace = new ArrayList<>();

  @Override public void require(Grant grant) {
    if (deny || !grant.equals(current)) throw new SecurityException("REVOKED");
  }

  @Override public byte[] archive(Grant grant, ExecutionPlan.NodeSpec spec) throws IOException {
    require(grant);
    var node = spec.resolved();
    var path = fixture.archives().get(node.packageDigest());
    if (wrongPackage && node.nodeId().equals(id("mean"))) path = path.resolveSibling("set-mean-1.0.1.zip");
    return Files.readAllBytes(path);
  }

  private Path attempt(Partition partition) { return root.resolve(partition.stageId().value() + ".json"); }

  private void save(Path file, byte[] bytes) throws IOException {
    var pending = Files.createTempFile(root, "pending-", ".tmp");
    Files.write(pending, bytes, StandardOpenOption.SYNC);
    Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  @Override public void retain(PartitionBatch batch) {
    try {
      save(attempt(batch.writer().partition()), WorkerPreparationCodec.write(batch).getBytes(UTF_8));
    } catch (IOException e) { throw new UncheckedIOException(e); }
    if (stopBeforeSubmit && batch.writer().equals(current.compute()))
      throw new IllegalStateException("STOP_BEFORE_SUBMIT");
  }

  @Override public Optional<PartitionBatch> original(Partition partition) {
    var file = attempt(partition);
    if (Files.notExists(file)) return Optional.empty();
    try {
      return Optional.of(WorkerPreparationCodec.read(Files.readAllBytes(file), PartitionBatch.class));
    } catch (IOException e) { throw new UncheckedIOException(e); }
  }

  @Override public Base base(PartitionSnapshot zero) {
    if (current.compute().ownerEpoch() == 1) return new Base(zero.checkpoint(), zero.bytes());
    try {
      return new Base(WorkerPreparationCodec.read(Files.readAllBytes(root.resolve("proof")), Checkpoint.class),
          Files.readAllBytes(root.resolve("snapshot")));
    } catch (IOException e) { throw new UncheckedIOException(e); }
  }

  private void takeover(int epoch) {
    current = new Grant(current.plan(), current.sdk(), current.snapshot(), current.destination(), current.binding(),
        current.readGrant(), current.topic(), 0,
        new Permit(current.intake().partition(), epoch, id("input-" + epoch)), current.intakeLog(),
        new Permit(current.compute().partition(), epoch, id("compute-" + epoch)), current.computeLog());
  }

  private TemperatureWorker open() throws Exception {
    var capacity = new Capacity(1, 65536);
    var limits = new Limits(1, 1, 1, 1, capacity, capacity, capacity, Duration.ofSeconds(1), true);
    return TemperatureWorker.open(current, this, root, settings, route, mirror, 2, limits);
  }

  private void through(TemperatureWorker worker, long next) {
    if (worker.head().nextPosition() < next)
      await().atMost(30, SECONDS).until(() -> worker.advance(Duration.ofMillis(300)));
    await().atMost(30, SECONDS).until(() -> worker.head().nextPosition() == next);
    assertEquals(next, worker.nextOffset());
    assertEquals(next, worker.head().commitSeq());
    assertEquals(worker.head(), worker.refresh().applied());
  }

  private HttpDelivery.Result poll(TemperatureWorker worker, HttpDelivery.Operation expected) throws Exception {
    var result = worker.deliver().toCompletableFuture().get(15, SECONDS);
    assertEquals(expected, result.operation());
    trace.add("epoch=" + current.compute().ownerEpoch() + " offsetNext=" + worker.nextOffset()
        + " fetched=" + worker.fetched() + " head=" + worker.head().commitSeq()
        + " " + result.operation() + " " + worker.backlog());
    return result;
  }

  @Test void frozenChainSurvivesLostReceiptAndInterruptedHandoff() throws Exception {
    try (var kafka = new SchedulerKafka(); var redis = new ProjectionRedis();
         var peer = new ReceiptPeer(new ResultDelivery.Target(id("A"), new Revision("7")))) {
      kafka.start();
      redis.start();
      settings = kafka.settings();
      route = peer.route(2);
      mirror = new RedisPartitionMirror(redis.client);
      var topic = kafka.newLog().log().topic();
      try (var control = new TemperatureControl(root, settings.get("bootstrap.servers").toString(), topic);
           var admin = Admin.create(settings)) {
        fixture = TemperatureFixture.freeze(root, KafkaPointReader.sourceIdentity(admin, topic));
        var input = new Partition(id("plant-a"), id("temperature-run"), id("V3"), id("input"), id("p0"));
        var output = new Partition(input.spaceId(), input.runScope(), input.version(), id("associate"), id("G1"));
        current = new Grant(fixture.plan(), LocalSdkBinding.fingerprint(root), fixture.snapshot(), fixture.destination(),
            route.target().binding(), PackageDigest.ofBytes(("test-host/plant-a/" + topic + "/0").getBytes(UTF_8)),
            topic, 0, new Permit(input, 1, id("input-1")), kafka.newLog(),
            new Permit(output, 1, id("compute-1")), kafka.newLog());
        trace.add("workerPid=" + ProcessHandle.current().pid() + " sdk=" + current.sdk().value()
            + " plan=" + current.plan().digest().value());
        trace.add("source=" + current.snapshot().stream().ref() + " target=" + current.binding());
        trace.add("intake=" + current.intakeLog() + " compute=" + current.computeLog());
        control.ready();
        trace.addAll(control.verify());
        seed(topic);
        var approved = route;
        try (var other = new ReceiptPeer("B")) {
          route = other.route(2);
          assertEquals("TEMPERATURE_HOST_MISMATCH", assertThrows(SecurityException.class, this::open).getMessage());
          assertTrue(other.requests.isEmpty());
        }
        route = approved;
        trace.add("target substitution rejected before polling");
        wrongPackage = true;
        assertEquals("WORKER_PACKAGE_DIGEST_MISMATCH", assertThrows(SecurityException.class, this::open).getMessage());
        assertTrue(peer.requests.isEmpty());
        wrongPackage = false;
        trace.add("set-mean 1.0.1 substituted for 1.0.0 rejected before polling");
        var key = RedisPartitionMirror.key(output);
        try (var worker = open()) {
          fixture.archives().forEach((digest, file) -> trace.add("loaded " + file.getFileName() + " " + digest.value()));
          through(worker, 1);
          poll(worker, HttpDelivery.Operation.IDLE);
          var checkpoint = worker.checkpoint();
          save(root.resolve("snapshot"), checkpoint.bytes());
          save(root.resolve("proof"), WorkerPreparationCodec.write(checkpoint.checkpoint()).getBytes(UTF_8));
          trace.add("checkpoint=" + checkpoint.checkpoint());
          through(worker, 2);
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, poll(worker, HttpDelivery.Operation.PUT).status().progress().state());
          through(worker, 3);
          peer.fault = ReceiptPeer.Fault.LOST;
          assertEquals(ResultDelivery.State.UNKNOWN, poll(worker, HttpDelivery.Operation.PUT).status().progress().state());
          assertEquals(2, peer.effects.size());
          deny = true;
          assertThrows(SecurityException.class, () -> worker.advance(Duration.ofMillis(300)));
          assertEquals(3, worker.fetched());
          trace.add("read grant revoked, offset 3 not fetched");
        }

        assertEquals(1, redis.client.del(key));
        trace.addAll(control.verify());
        deny = false;
        takeover(2);
        try (var worker = open()) {
          assertEquals(3, worker.head().nextPosition());
          assertTrue(redis.client.exists(key));
          trace.add("Redis key deleted and restored from checkpoint 1 plus batches 2 and 3");
          assertEquals(0, worker.fetched());
          peer.fault = ReceiptPeer.Fault.NONE;
          var lookup = poll(worker, HttpDelivery.Operation.GET);
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, lookup.status().progress().state());
          assertEquals(peer.requests.get(1).attemptId(), lookup.attempt().attemptId().value());
          assertEquals(peer.effects.get(lookup.attempt().effectId().value()).proof().receiptId(),
              lookup.status().progress().receiptId().value());
          stopBeforeSubmit = true;
          await().atMost(20, SECONDS).until(() -> {
            try { worker.advance(Duration.ofMillis(300)); }
            catch (IllegalStateException failure) {
              assertEquals("TEMPERATURE_RECOVERY_REQUIRED", failure.getMessage());
              assertEquals("STOP_BEFORE_SUBMIT", failure.getCause().getMessage());
              return true;
            }
            return false;
          });
          assertEquals(4, worker.nextOffset());
          assertEquals(3, worker.head().nextPosition());
          poll(worker, HttpDelivery.Operation.IDLE);
        }

        stopBeforeSubmit = false;
        takeover(3);
        try (var worker = open()) {
          through(worker, 4);
          assertEquals(0, worker.fetched());
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, poll(worker, HttpDelivery.Operation.PUT).status().progress().state());
        }

        takeover(4);
        try (var worker = open()) {
          through(worker, 4);
          assertFalse(worker.advance(Duration.ofSeconds(1)));
          assertEquals(0, worker.fetched());
          poll(worker, HttpDelivery.Operation.IDLE);
          assertEquals(3, worker.backlog().confirmed());
          assertEquals(0, worker.backlog().outstanding());
        }
        assertEquals(List.of("PUT", "PUT", "GET", "PUT"), peer.requests.stream().map(ReceiptPeer.Request::method).toList());
        assertEquals(List.of(25., 30., 35.), peer.effects.values().stream().map(effect -> {
          var mean = WorkerPreparationCodec.read(effect.payload().getBytes(UTF_8), PointUpdate.Mean.class);
          assertEquals("G1", mean.groupId());
          return mean.meanC();
        }).toList());
        assertTrue(admin.listGroups().all().get(20, SECONDS).isEmpty());
        trace.add("Kafka consumer groups=0");
        trace.addAll(control.verify());
        trace.add(WorkerPreparationCodec.write(peer.requests));
        trace.add(WorkerPreparationCodec.write(peer.effects));
        Files.write(Path.of("target/temperature-worker.txt"), trace);
      }
    }
  }

  private void seed(String topic) throws Exception {
    var rows = Files.readAllLines(Path.of("../build-verification/src/test/resources/group-temperature/v1/readings.jsonl"));
    var baseline = new PointGroup(fixture.snapshot(), 15000);
    var values = new ArrayList<Double>();
    try (var producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
      for (int i = 0; i < 4; i++) {
        var raw = rows.get(i);
        var sent = producer.send(new ProducerRecord<>(topic, 0, null, raw)).get(20, SECONDS);
        assertEquals(i, sent.offset());
        trace.add("offset=" + i + " " + raw);
        var readings = new DataStreamJsonCodec().parse(fixture.snapshot().stream(), 0, i, raw);
        baseline.evaluate(readings).mean().ifPresent(values::add);
      }
    }
    assertEquals(List.of(25., 30., 35.), values);
    trace.add("M1 PointGroup=" + values);
  }
}
