package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;

/** 两个独立单节点集群。外部消息写入后关闭交付会话，故意不提交本地回执。 */
class TargetKafkaIT extends TargetFixture {
  TargetKafkaIT() throws IOException {}

  private Map<String, Object> settings(JournalBroker broker) {
    return Map.of("bootstrap.servers", "127.0.0.1:" + broker.port);
  }

  private Uuid create(JournalBroker broker, String topic, int partitions) throws Exception {
    try (var admin = Admin.create(settings(broker))) {
      var created = admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1)
          .configs(Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))));
      created.all().get(30, SECONDS);
      return created.topicId(topic).get(15, SECONDS);
    }
  }

  @Test void externalWriteBeforeLocalConfirmationRecoversExactOffsetWithoutReplay() throws Exception {
    var trace = new ArrayList<String>();
    var next = add(start, calculation("U01", "alarm", b.target()));
    var after = add(next, calculation("U01", "recovery", b.target()));
    try (var platform = new JournalBroker(); var external = new JournalBroker()) {
      platform.start();
      external.start();
      assertNotEquals(external.clusterId, platform.clusterId);
      var log = new KafkaBatchLog.Binding(platform.clusterId, create(platform, "progress", 1),
          new TopicPartition("progress", 0));
      var topic = create(external, "alarm", 3);
      var destination = new KafkaTarget.Destination(external.clusterId, topic, "alarm", 3);
      trace.add("platform=" + log + " external=" + destination);

      RuntimeDelivery originalAttempt;
      Identity proof;
      try (var journal = DeliveryJournal.open(settings(platform), log, start, 1, this);
           var target = new KafkaTarget(target(right), destination, settings(external))) {
        journal.scan(next);
        var item = journal.items(right, 0, 1).get(0).responsibility();
        originalAttempt = journal.reserve(item.effectId(), payload);

        var wrong = new KafkaTarget.Destination(platform.clusterId, topic, "alarm", 3);
        try (var invalid = new KafkaTarget(target(right), wrong, settings(external))) {
          assertEquals("DELIVERY_DESTINATION_CHANGED", assertThrows(IllegalStateException.class,
              () -> invalid.write(item, originalAttempt, payload, journal::requireWriter)).getMessage());
        }

        var evidence = target.write(item, originalAttempt, payload, journal::requireWriter);
        assertEquals(CONFIRMED, evidence.finding());
        proof = evidence.receipt();
        assertEquals(1, journal.progress(right).inFlight());
        trace.add("before close without reconcile attempt=" + originalAttempt.attemptId() + " ack=" + proof);
      }

      RuntimeDelivery second;
      try (var journal = DeliveryJournal.open(settings(platform), log, start, 2, this);
           var target = new KafkaTarget(target(right), destination, settings(external))) {
        var delivery = new TargetDelivery(journal, this, many, Map.of(right, new Route(target, one, many)));
        delivery.scan(reserve(delivery, after));
        assertTrue(delivery.poll(right, SEND).isEmpty());
        assertEquals(1, delivery.status(right).unknown());
        var found = delivery.poll(right, LOOKUP).orElseThrow();
        assertEquals(originalAttempt, found.attempt());
        assertEquals(proof, found.evidence().receipt());
        assertEquals(next, journal.releaseThrough());
        trace.add("read_committed lookup=" + found.evidence());

        var written = delivery.poll(right, SEND).orElseThrow();
        second = written.attempt();
        assertEquals(CONFIRMED, written.evidence().finding());
        assertEquals(after, journal.releaseThrough());
        trace.add("second=" + written.evidence() + " status=" + delivery.status(right));
      }

      try (var journal = DeliveryJournal.open(settings(platform), log, start, 3, this)) {
        assertEquals(after, journal.releaseThrough());
        var attempts = journal.item(originalAttempt.effectId()).attempts();
        assertEquals(1, attempts.size());
        assertEquals(proof, attempts.get(0).delivery().confirmation().receiptId());
        assertEquals(2, journal.progress(right).confirmed());
        trace.add("replayed confirmation=" + attempts.get(0).delivery().confirmation());
      }

      var config = new HashMap<>(settings(external));
      config.put("enable.auto.commit", false);
      config.put("isolation.level", "read_committed");
      try (var reader = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
        var logs = List.of(new TopicPartition("alarm", 0), new TopicPartition("alarm", 1),
            new TopicPartition("alarm", 2));
        reader.assign(logs);
        reader.seekToBeginning(logs);
        var end = reader.endOffsets(logs);
        assertEquals(2, end.values().stream().mapToLong(Long::longValue).sum());
        int partition = end.entrySet().stream().filter(e -> e.getValue() == 2L)
            .findFirst().orElseThrow().getKey().partition();
        assertEquals("kafka:" + external.clusterId + ":" + topic + ":alarm:" + partition + ":0", proof.value());
        var expected = new ArrayDeque<>(List.of(originalAttempt, second));
        long deadline = System.nanoTime() + SECONDS.toNanos(15);
        while (!expected.isEmpty() && System.nanoTime() < deadline) {
          for (var record : reader.poll(Duration.ofMillis(250))) {
            var attempt = expected.removeFirst();
            assertEquals(partition, record.partition());
            assertEquals("unit/U01", new String(record.key(), UTF_8));
            assertArrayEquals(payload, record.value());
            assertEquals(attempt.effectId().value(), new String(record.headers().lastHeader("effectId").value(), UTF_8));
            assertEquals(attempt.attemptId().value(), new String(record.headers().lastHeader("attemptId").value(), UTF_8));
            trace.add("external partition=" + partition + " offset=" + record.offset()
                + " effect=" + attempt.effectId() + " attempt=" + attempt.attemptId());
          }
        }
        assertTrue(expected.isEmpty());
      }
    }
    Files.write(Path.of("target/target-kafka.txt"), trace);
  }
}
