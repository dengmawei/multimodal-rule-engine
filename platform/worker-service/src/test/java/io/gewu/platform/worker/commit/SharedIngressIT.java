package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.IsolationLevel;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** 两套独占 KRaft。来源与运行日志分属两个集群，提交成功后的超时由测试注入。 */
class SharedIngressIT {
  private static final Identity VERSION = id("counter-v1");
  private static final Routing ROUTING = (space, run, version, stage, key) -> id("p" + key.value().substring(1));
  private static final IngressRun.Access ALLOW = (plan, permit) -> {};
  private static final Map<Identity, List<Identity>> ALL = Map.of(
      id("D1"), List.of(id("g1")), id("D2"), List.of(id("g2")), id("D3"), List.of(id("g1"), id("g2")));
  private final List<String> trace = new ArrayList<>();
  private final Set<Identity> effects = new HashSet<>();

  private static Identity id(String value) { return new Identity(value); }
  private static Permit permit(Partition partition, int epoch) {
    return new Permit(partition, epoch, id("owner-" + epoch));
  }

  private static Subscription plan(Identity source, String run, String grant) {
    var ref = new StreamRef(id("plant"), source, id("pump"), new Revision("1"), new Revision("1"));
    var stream = new DataStreamContract(1, ref,
        List.of(new PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "C")));
    var key = new Key(stream, PackageDigest.ofBytes(grant.getBytes(UTF_8)), id("live"));
    return new Subscription(key, new Partition(id("plant"), id(run), id("v1"), id("read"), id("in")),
        Map.of(0, 0L, 1, 0L), id("compute"), grant.equals("all") ? ALL : Map.of(id("D2"), List.of(id("g2"))));
  }

  private static String raw(String device) {
    return "{\"deviceId\":\"" + device + "\",\"timestamp\":100,\"properties\":{\"de\":10}}";
  }

  private static void send(KafkaProducer<String, String> writer, String topic, int p, long n, String d) throws Exception {
    assertEquals(n, writer.send(new ProducerRecord<>(topic, p, null, raw(d))).get(20, SECONDS).offset());
  }

  private Identity seed(Map<String, Object> settings, String topic) throws Exception {
    try (var admin = Admin.create(settings)) {
      admin.createTopics(List.of(new NewTopic(topic, 2, (short) 1))).all().get(30, SECONDS);
      var config = new HashMap<>(settings);
      config.put("transactional.id", "isolated-source");
      try (var writer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer());
           var aborted = new KafkaProducer<>(config, new StringSerializer(), new StringSerializer())) {
        send(writer, topic, 0, 0, "D1");
        aborted.initTransactions();
        aborted.beginTransaction();
        send(aborted, topic, 0, 1, "D3");
        aborted.abortTransaction();
        // 协调器返回时事务标记可能尚未抵达来源分区。等稳定末端包含标记后再写入固定位置样本。
        var partition = new TopicPartition(topic, 0);
        await().atMost(30, SECONDS).until(() -> admin.listOffsets(Map.of(partition, OffsetSpec.latest()),
            new ListOffsetsOptions(IsolationLevel.READ_COMMITTED)).partitionResult(partition)
            .get(10, SECONDS).offset() == 3);
        send(writer, topic, 0, 3, "D3");
        send(writer, topic, 0, 4, "D1");
        send(writer, topic, 1, 0, "D2");
        send(writer, topic, 1, 1, "D9");
      }
      return KafkaPointReader.sourceIdentity(admin, topic);
    }
  }

  private Read poll(SharedKafkaReader reader, Request request) {
    long deadline = System.nanoTime() + SECONDS.toNanos(25);
    while (System.nanoTime() < deadline) {
      var result = reader.poll(request, Duration.ofMillis(500));
      if (result.isPresent()) return result.get();
    }
    return fail("未取得来源记录 " + request.cursor());
  }

  private PartitionJournal timeout(SchedulerKafka kafka, Binding log, Boundary start, Identity version, Access access) {
    var delegate = kafka.newFaultLog(log);
    return new PartitionJournal(start, version, permit(start.partition(), 1), access, new Log() {
      @Override public void fenceAndReplay(Consumer<Entry> reader) { delegate.fenceAndReplay(reader); }
      @Override public void append(Entry entry, Runnable check) {
        delegate.append(entry, check);
        if (entry.batch() != null) throw new IllegalStateException("INJECTED_AFTER_COMMIT");
      }
      @Override public void close() { delegate.close(); }
    });
  }

  @Test void sharedAcrossRunsAndRecoverBothSidesOfHandoff() throws Exception {
    try (var source = new JournalBroker(); var kafka = new SchedulerKafka()) {
      source.start();
      kafka.start();
      var settings = Map.<String, Object>of("bootstrap.servers", "127.0.0.1:" + source.port);
      var topic = "gewu-input-" + UUID.randomUUID();
      var origin = seed(settings, topic);
      var fast = plan(origin, "fast", "all");
      var slow = plan(origin, "slow", "all");
      var limited = plan(origin, "limited", "second");
      var firstLog = kafka.newLog();
      assertNotEquals(source.clusterId, firstLog.clusterId());
      trace.add("source=" + origin.value() + " destination=" + firstLog.clusterId());

      try (var shared = new SharedKafkaReader(settings, topic, fast.key(), 1024);
           var separate = new SharedKafkaReader(settings, topic, limited.key(), 1024);
           var delayed = kafka.open(kafka.newLog(), slow.start(), IngressRun.VERSION, permit(slow.ingress(), 1));
           var isolated = kafka.open(kafka.newLog(), limited.start(), IngressRun.VERSION, permit(limited.ingress(), 1))) {
        var b = new IngressRun(slow, ROUTING, ALLOW, permit(slow.ingress(), 1), delayed);
        var c = new IngressRun(limited, ROUTING, ALLOW, permit(limited.ingress(), 1), isolated);
        assertThrows(SecurityException.class, () -> shared.poll(c.request(0), Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
            () -> shared.pollGroup(List.of(b.request(0), c.request(0)), Duration.ZERO));
        Read reread;
        var retained = new AtomicReference<Attempt>();
        try (var original = timeout(kafka, firstLog, fast.start(), IngressRun.VERSION, new JournalSamples.Access())) {
          var a = new IngressRun(fast, ROUTING, ALLOW, permit(fast.ingress(), 1), original);
          var request = a.request(0);
          assertEquals(1, SharedIngress.group(List.of(request, b.request(0))).size());
          var row = poll(shared, request);
          assertEquals(0, row.offset());
          var failure = assertThrows(Uncertain.class,
              () -> request.commit(row, batch -> retained.set(batch.reference())));
          assertEquals(retained.get(), failure.attempt());
          assertEquals(Outcome.UNKNOWN, original.lookup(retained.get()).outcome());
          assertThrows(IllegalStateException.class, () -> a.request(0));
          reread = poll(shared, b.request(0));
          assertTrue(b.request(0).commit(row, batch -> {}));
        }

        try (var recovered = kafka.open(firstLog, fast.start(), IngressRun.VERSION, permit(fast.ingress(), 2))) {
          assertEquals(Outcome.COMMITTED, recovered.lookup(retained.get()).outcome());
          var a = new IngressRun(fast, ROUTING, ALLOW, permit(fast.ingress(), 2), recovered);
          assertEquals(1, a.next().get(0));
          assertEquals(0, c.next().get(0));
          assertFalse(a.request(0).commit(reread, batch -> fail()));
          var replay = poll(separate, c.request(0));
          assertTrue(c.request(0).commit(replay, batch -> {}));
          trace.add("ingress lostAck=UNKNOWN takeover=COMMITTED fast=1 slow=1 limited=0 before separate read");

          for (int p : List.of(1, 0, 1, 0)) {
            var groups = SharedIngress.group(List.of(a.request(p), b.request(p), c.request(p)));
            assertEquals(2, groups.size());
            for (var group : groups.values()) {
              var reader = group.size() == 2 ? shared : separate;
              var deadline = System.nanoTime() + SECONDS.toNanos(25);
              List<Handoff> handoffs;
              do {
                handoffs = reader.pollGroup(group, Duration.ofMillis(500));
              } while (handoffs.isEmpty() && System.nanoTime() < deadline);
              assertEquals(group.size(), handoffs.size());
              for (var handoff : handoffs) assertTrue(handoff.commit(batch -> {}));
            }
          }
          assertEquals(6, shared.fetched());
          assertEquals(5, separate.fetched());
          for (var run : List.of(a, b, c)) assertEquals(Map.of(0, 5L, 1, 2L), run.next());
          trace.add("unique=5 sharedWithOneReplay=" + shared.fetched() + " separate=" + separate.fetched()
              + " total=" + (shared.fetched() + separate.fetched()) + " logical=15");
          audit(recovered, false);
          audit(delayed, false);
          audit(isolated, true);
          targets(kafka, a, b, c);
        }
      }
      Files.write(Path.of("target", "shared-ingress.txt"), trace);
    }
  }

  private void audit(PartitionJournal journal, boolean restricted) {
    var positions = List.of("0/0", "1/0", "0/3", "1/1", "0/4");
    var devices = List.of("D1", "D2", "D3", "D9", "D1");
    var routes = restricted ? List.of("", "p2", "", "", "") : List.of("p1", "p2", "p1,p2", "", "p1");
    assertEquals(5, journal.head().commitSeq());
    for (int i = 0; i < positions.size(); i++) {
      var step = journal.committed(i + 1).steps().get(0);
      var trigger = step.trigger();
      var actual = trigger.sourcePartition() + "/" + trigger.offset();
      assertEquals(positions.get(i), actual);
      assertEquals(raw(devices.get(i)), new String(PartitionUpdate.decode(step.source()), UTF_8));
      var targets = String.join(",", step.downstream().stream().map(s -> s.partition().value()).toList());
      assertEquals(routes.get(i), targets);
      trace.add(journal.head().partition().runScope().value() + " source=" + actual + " device="
          + trigger.itemId().value() + " stagePosition=" + step.position() + " targets=[" + targets + "]");
    }
  }

  private Access verified(IngressRun run) {
    return new JournalSamples.Access() {
      @Override public void requireAccepted(PartitionBatch batch) { run.requireAccepted(batch); }
    };
  }

  private Boundary start(String run, String target) {
    return new Boundary(new Partition(id("plant"), id(run), id("v1"), id("compute"), id(target)),
        0, 0, PackageDigest.ofBytes(new byte[0]));
  }

  private IngressTarget register(PartitionScheduler<Integer> pool, IngressRun run, PartitionJournal journal,
                                 Permit owner) {
    var target = new IngressTarget(run, owner, journal);
    var head = target.reconcile();
    pool.register(owner, head, VERSION, Math.toIntExact(head.nextPosition()), new Quota(5, 2, 1),
        (previous, event) -> {
          var body = Integer.toString(previous + 1).getBytes(UTF_8);
          var result = new ResultDelivery.Result(id("plant"), owner.partition().runScope(), id("count"),
              event.trigger(), id("out"), 0);
          var delivery = new ResultDelivery(result, new ResultDelivery.Target(id("sink"), new Revision("1")),
              PackageDigest.ofBytes(body));
          var output = new PartitionUpdate.Output(delivery, PartitionUpdate.encode(body));
          return new Candidate<>(previous + 1, new Step(event.position(), event.kind(), event.trigger(),
              event.source(), List.of(), List.of(), List.of(), List.of(output)));
        }, batch -> {}, journal);
    return target;
  }

  private void targets(SchedulerKafka kafka, IngressRun a, IngressRun b, IngressRun c) throws Exception {
    var capacity = new Capacity(10, 20000);
    var limits = new Limits(2, 2, 2, 5, capacity, capacity, new Capacity(1, 20000), Duration.ofSeconds(1), true);
    var start = start("slow", "p1");
    var log = kafka.newLog();
    var first = permit(start.partition(), 1);
    try (var pool = new PartitionScheduler<Integer>(limits, ROUTING);
         var lost = timeout(kafka, log, start, VERSION, verified(b))) {
      var slow = register(pool, b, lost, first);
      assertEquals(Admission.ACCEPTED, slow.offer(pool).orElseThrow());
      await().atMost(30, SECONDS).until(() -> pool.status(first).phase() == Phase.UNKNOWN);
      assertEquals(Admission.STOPPED, slow.offer(pool).orElseThrow());
      assertEquals(0, pool.status(first).head().nextPosition());
      var original = pool.status(first).pending();
      assertEquals(Outcome.UNKNOWN, lost.lookup(original).outcome());

      drain(pool, kafka, a, start("fast", "p1"), kafka.newLog(), null, List.of("0/0", "0/3", "0/4"));
      drain(pool, kafka, a, start("fast", "p2"), kafka.newLog(), null, List.of("1/0", "0/3"));
      drain(pool, kafka, b, start("slow", "p2"), kafka.newLog(), null, List.of("1/0", "0/3"));
      drain(pool, kafka, c, start("limited", "p2"), kafka.newLog(), null, List.of("1/0"));
      assertEquals(Phase.UNKNOWN, pool.status(first).phase());
      trace.add("slow/p1 UNKNOWN localNext=0 otherCommitted=" + effects.size());
      drain(pool, kafka, b, start, log, original, List.of("0/0", "0/3", "0/4"));
      assertEquals(11, effects.size());
      trace.add("uniqueEffectIds=" + effects.size());
    }
  }

  private void drain(PartitionScheduler<Integer> pool, SchedulerKafka kafka, IngressRun run,
                     Boundary start, Binding log, Attempt original, List<String> expected) {
    var owner = permit(start.partition(), original == null ? 1 : 2);
    try (var journal = new PartitionJournal(start, VERSION, owner, verified(run), kafka.newFaultLog(log))) {
      if (original != null) {
        var proof = journal.lookup(original);
        assertEquals(Outcome.COMMITTED, proof.outcome());
        pool.resolve(original.writer(), proof);
        trace.add("slow/p1 takeover=COMMITTED resume=" + proof.attempt().result().nextPosition());
      }
      var target = register(pool, run, journal, owner);
      for (int i = original == null ? 0 : 1; i < expected.size(); i++)
        assertEquals(Admission.ACCEPTED, target.offer(pool).orElseThrow());
      assertTrue(target.offer(pool).isEmpty());
      await().atMost(30, SECONDS).until(() -> pool.status(owner).head().nextPosition() == expected.size());
      assertEquals(expected.size(), target.reconcile().commitSeq());

      for (int i = 0; i < expected.size(); i++) {
        var step = journal.committed(i + 1).steps().get(0);
        var actual = step.trigger().sourcePartition() + "/" + step.trigger().offset();
        assertEquals(expected.get(i), actual);
        assertEquals(i, step.position());
        var output = step.deliveries().get(0);
        assertEquals(Integer.toString(i + 1), new String(PartitionUpdate.decode(output.payload()), UTF_8));
        var effect = output.delivery().effectId();
        assertTrue(effects.add(effect));
        trace.add(start.partition().runScope().value() + "/" + start.partition().partitionId().value()
            + " next=" + (i + 1) + " source=" + actual + " " + effect.value());
      }
    }
  }
}
