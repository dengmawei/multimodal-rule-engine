package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.WireException;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** 独占回环 Kafka 的来源、事务日志及独立备份消费组。仅归档落点与授权由夹具提供。 */
class BranchIngressIT {
  private static Identity id(String value) { return new Identity(value); }
  private static final Identity SPACE = id("plant");
  private static final Identity FAST = id("fast"), FULL = id("full");
  private static final Lane A = new Lane(0, id("D1"));
  private static final List<Identity> POINTS = List.of(id("inlet"), id("outlet"));

  private static Subscription plan(Identity source, String run) {
    var ref = new StreamRef(SPACE, source, id("pump"), new Revision("1"), new Revision("2"));
    var stream = new DataStreamContract(1, ref, POINTS.stream()
        .map(p -> new PointField("properties." + p.value(), p, ValueType.Primitive.FLOAT64, "MPa")).toList());
    var key = new Key(stream, PackageDigest.ofBytes("scope".getBytes(UTF_8)), id("live"));
    var partition = new Partition(SPACE, id(run), id("v2"), id("source"), id("in"));
    var inputs = List.of(new Input(A, POINTS));
    return Subscription.timed(key, partition, Map.of(0, 0L), id("compute"), List.of(
        new IngressBranch(ref, FAST, id("P101"), Policy.TIMELY, ProgressSource.NONE, 0, 15000, inputs),
        new IngressBranch(ref, FULL, id("P101"), Policy.STRICT, ProgressSource.VERIFIED_MARKER, 0, 15000, inputs)));
  }

  private static Permit owner(Subscription plan, int epoch) {
    return new Permit(plan.ingress(), epoch, id("p" + epoch));
  }

  private static IngressRun open(Subscription plan, int epoch, PartitionJournal journal) {
    return new IngressRun(plan, (space, run, version, stage, key) -> key,
        (s, p) -> {}, owner(plan, epoch), journal, (s, p, c) -> {}, Clock.systemUTC());
  }

  private static List<Handoff> poll(SharedKafkaReader reader, Request... requests) {
    long deadline = System.nanoTime() + SECONDS.toNanos(20);
    while (System.nanoTime() < deadline) {
      var batch = reader.pollGroup(List.of(requests), Duration.ofMillis(500));
      if (!batch.isEmpty()) return batch;
    }
    return fail("missing source");
  }

  @Test void independentBackupIncludesFilteredAndMalformedRecordsWhileTimedJournalRecovers() throws Exception {
    var topic = "pump-" + UUID.randomUUID();
    var raw = "{\"deviceId\":\"D1\",\"timestamp\":5,\"properties\":{\"inlet\":0.50,\"outlet\":1.20}}";
    var originals = List.of(raw, raw.replace("D1", "D9"), "{}");
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var settings = kafka.settings();
      try (var admin = Admin.create(settings)) {
        admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
            .configs(Map.of("message.timestamp.type", "LogAppendTime")))).all().get(30, SECONDS);
        var stamps = new ArrayList<Long>();
        try (var writer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
          for (var value : originals) {
            var metadata = writer.send(new ProducerRecord<>(topic, 0, null, value)).get(20, SECONDS);
            assertEquals(stamps.size(), metadata.offset());
            stamps.add(metadata.timestamp());
          }
        }

        var origin = KafkaPointReader.sourceIdentity(admin, topic);
        var source = new Source(SPACE, origin);
        var primary = plan(origin, "primary");
        var other = plan(origin, "other");
        var binding = kafka.newLog();
        var ref = primary.key().stream().ref();
        var trace = new ArrayList<String>();
        trace.add("source=" + origin.value() + " partition=0 appendMillis=" + stamps);
        try (var reader = new SharedKafkaReader(settings, topic, primary.key(), 4096,
                 SharedKafkaReader.FirstReceipt.platformAppendTime());
             var first = kafka.open(binding, primary.start(), primary.version(), owner(primary, 1));
             var second = kafka.open(kafka.newLog(), other.start(), other.version(), owner(other, 1))) {
          var run = open(primary, 1, first);
          var peer = open(other, 1, second);
          run.control(new Control(ref, Action.CUTOFF, List.of(), FAST, 10L, 10L), b -> {});
          var shared = poll(reader, run.request(0), peer.request(0));
          assertEquals(1, reader.fetched());
          assertSame(shared.get(0).read(), shared.get(1).read());
          assertEquals(stamps.get(0), shared.get(0).read().firstReceivedAtMillis());
          assertTrue(shared.get(0).commit(b -> {}));
          assertTrue(shared.get(1).commit(b -> {}));
          assertFalse(shared.get(0).commit(b -> fail()));
          var messages = first.committed(2).steps().get(0).downstream();
          assertEquals(2, messages.size());
          var fast = Frame.decode(messages.get(0).payload());
          var full = Frame.decode(messages.get(1).payload());
          assertTrue(fast.late());
          assertFalse(full.late());
          assertEquals(2, full.sample().rule().requiredPoints().size());
          assertEquals(1, full.sample().reports().size());
          assertEquals(raw, new String(PartitionUpdate.decode(full.source()), UTF_8));
          assertEquals(stamps.get(0), full.reading().firstReceivedAtMillis());
          trace.add("offset=" + shared.get(0).read().offset() + " subscribers=" + shared.size()
              + " dispatches=" + messages.size() + " fastLate=" + fast.late() + " fullLate=" + full.late()
              + " points=" + full.points() + " receipt=" + full.reading().firstReceivedAtMillis());

          assertTrue(poll(reader, run.request(0)).get(0).commit(b -> assertTrue(b.steps().get(0).downstream().isEmpty())));
          run.control(new Control(ref, Action.PROGRESS, List.of(new Proof(A, 1, 2, 10L)), null, null, null), b -> {});
          assertThrows(WireException.class, () -> poll(reader, run.request(0)));
          assertEquals(3, reader.fetched());
          assertEquals(2L, run.next().get(0));
          assertEquals(1L, peer.next().get(0));
          trace.add("primaryNext=" + run.next().get(0) + " peerNext=" + peer.next().get(0)
              + " fetched=" + reader.fetched() + " filteredOffset=" + first.committed(3).steps().get(0).trigger().offset()
              + " filteredDispatches=" + first.committed(3).steps().get(0).downstream().size()
              + " rejectedOffset=" + run.request(0).cursor().from());
        }

        // 计算已停，独立消费组仍能越过被过滤和解析失败的原文，原地址和可逆字节逐条核对。
        var saved = new ConcurrentHashMap<Offset, String>();
        var backup = new KafkaRawBackup(source, topic, settings, saved::putAll);
        var thread = new Thread(backup, "isolated-backup");
        thread.start();
        try {
          await().atMost(40, SECONDS).until(() -> {
            if (saved.size() != originals.size()) return false;
            var group = admin.listConsumerGroupOffsets(KafkaRawBackup.groupId(source))
                .partitionsToOffsetAndMetadata().get(10, SECONDS);
            var committed = group.get(new TopicPartition(topic, 0));
            return committed != null && committed.offset() == 3;
          });
        } finally {
          thread.interrupt();
          thread.join(15000);
          assertFalse(thread.isAlive());
        }
        var offsets = admin.listConsumerGroupOffsets(KafkaRawBackup.groupId(source))
            .partitionsToOffsetAndMetadata().get(10, SECONDS);
        trace.add("backupNext=" + offsets.get(new TopicPartition(topic, 0)).offset());
        for (int i = 0; i < originals.size(); i++) {
          var bytes = Base64.getDecoder().decode(saved.get(new Offset(source, 0, i)));
          assertArrayEquals(originals.get(i).getBytes(UTF_8), bytes);
          trace.add("backupOffset=" + i + " matched=" + PackageDigest.ofBytes(bytes).value());
        }

        try (var recovered = kafka.open(binding, primary.start(), primary.version(), owner(primary, 2))) {
          var run = open(primary, 2, recovered);
          assertEquals(2L, run.next().get(0));
          assertEquals(10L, run.status(FULL).closedThrough());
          assertEquals(10L, run.status(FAST).closedThrough());
          assertEquals(stamps.get(0), run.status(FULL).positions().get(0).firstReceivedAtMillis());
          trace.add("recoveredNext=" + run.next().get(0) + " W=" + run.status(FULL).closedThrough()
              + " cutoff=" + run.status(FAST).closedThrough());
          Files.write(Path.of("target/branch-ingress.txt"), trace, UTF_8);
        }
      }
    }
  }
}
