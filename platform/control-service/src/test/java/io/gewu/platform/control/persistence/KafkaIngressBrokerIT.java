package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Command;
import io.gewu.platform.control.domain.RunStart.Spec;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.KafkaIngressConsumer;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 Kafka 和 MySQL。只使用明确指定的本机 broker 及本次创建的 Topic。 */
class KafkaIngressBrokerIT {
  @Test @Timeout(180)
  void aLostReplyResumesAtTheDurableOffsetAndSkipsAbortedKafkaRecords() throws Exception {
    String broker = System.getProperty("kafka.fixture.bootstrap");
    assertNotNull(broker);
    assertTrue(broker.matches("127\\.0\\.0\\.1:[1-9][0-9]{0,4}"));
    String fixture = "gewu-ingress-" + UUID.randomUUID();
    var nativePartition = new TopicPartition(fixture, 0);
    try (var admin = Admin.create(Map.of("bootstrap.servers", broker));
        var db = ControlPersistence.dataSource(TimeInputExternalIT.configuration(Path.of(System.getProperty("t02.connections"))))) {
      admin.createTopics(List.of(new NewTopic(fixture, 1, (short) 1))).all().get(15, TimeUnit.SECONDS);
      try {
        TimeInputExternalIT.applyInputMigration(db);
        TimeInputExternalIT.applyMigration(db, "V040__task_kafka_source_checkpoint.sql");
        var store = TimeInputExternalIT.store(db, true);
        byte[] planBytes = Files.readAllBytes(Path.of(System.getProperty("time.input.plan")));
        var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(planBytes), new String(planBytes, StandardCharsets.UTF_8));
        var plan = ExecutionPlanCodec.read(frozen);
        var actor = TimeInputExternalIT.actor(fixture);
        var command = new Command("kafka-start", "time-task", "time-graph", "1", plan.planFingerprint().value());
        var run = store.fix(actor, store.accept(actor, command), Spec.from(command, frozen));
        var nativeIdentity = KafkaIngressConsumer.describe(admin, fixture).get(0);
        var registration = new KafkaIngress.Registration(new Revision("1"),
            List.of(new KafkaIngress.Start(nativeIdentity, 0)), null, null);
        var cursor = store.registerKafkaIngress(actor, run, registration).get(0);
        var lane = new InputProgress.Dependency(nativeIdentity.sourceId(), cursor.laneId(), 1);
        var duplicate = KafkaIngress.Body.data(TimeInputExternalIT.data(lane, 1, "duplicate-batch").input().eventPayload());
        var rollback = assertThrows(KafkaIngress.BatchRejected.class, () -> store.acceptKafkaBatch(actor, run, nativeIdentity, 0, List.of(
            new KafkaIngress.PolledRecord(0, null, duplicate), new KafkaIngress.PolledRecord(1, null, duplicate))));
        assertEquals(1, rollback.prefixLength());
        assertEquals(cursor, store.readKafkaIngress(actor, run).get(0));
        assertEquals(0, store.readTimeInput(actor, run).lanes().get(0).admitted());
        var settings = producerSettings(broker);
        try (var producer = new KafkaProducer<byte[], byte[]>(settings)) {
          publish(producer, fixture, lane, "sample-1");
          settings.setProperty("transactional.id", fixture);
          try (var transaction = new KafkaProducer<byte[], byte[]>(settings)) {
            transaction.initTransactions();
            transaction.beginTransaction();
            publish(transaction, fixture, lane, "aborted");
            transaction.abortTransaction();
          }
          publish(producer, fixture, lane, "sample-2");
        }

        var checkpointReadable = new AtomicBoolean(true);
        try (var adapter = new KafkaIngressConsumer(new KafkaConsumer<>(consumerSettings(broker, fixture)), admin, fixture,
            () -> {
              if (!checkpointReadable.get()) throw new IllegalStateException("INJECTED_CHECKPOINT_READ_DOWN");
              return store.readKafkaIngress(actor, run);
            }, (partition, expected, records) -> {
              var first = records.get(0);
              store.acceptKafkaIngress(actor, run, partition, expected, first.offset(), first.leaderEpoch(), first.body());
              // 接管响应丢失，且适配器无法立即读回检查点。必须重建消费者，不能继续使用内存位置。
              checkpointReadable.set(false);
              throw new IllegalStateException("INJECTED_AFTER_MYSQL_COMMIT");
            })) {
          var failed = assertThrows(IllegalStateException.class, () -> pollUntil(adapter, 1));
          assertEquals("KAFKA_SOURCE_CHECKPOINT_RESTORE_FAILED", failed.getMessage());
          assertEquals("INJECTED_AFTER_MYSQL_COMMIT", failed.getCause().getMessage());
          assertEquals("INJECTED_CHECKPOINT_READ_DOWN", failed.getCause().getSuppressed()[0].getMessage());
        }
        assertEquals(1, store.readKafkaIngress(actor, run).get(0).admitted());
        var prior = admin.listConsumerGroupOffsets(fixture).partitionsToOffsetAndMetadata().get(15, TimeUnit.SECONDS);
        assertFalse(prior.containsKey(nativePartition));

        var reopened = TimeInputExternalIT.store(db, true);
        try (var adapter = new KafkaIngressConsumer(new KafkaConsumer<>(consumerSettings(broker, fixture)), admin, fixture,
            () -> reopened.readKafkaIngress(actor, run), (partition, expected, records) ->
                reopened.acceptKafkaBatch(actor, run, partition, expected, records))) {
          pollUntil(adapter, 1);
        }
        var after = reopened.readKafkaIngress(actor, run).get(0);
        assertEquals(2, after.admitted());
        assertTrue(after.nextOffset() > after.admitted(), "已中止交易留下 broker 空洞，逻辑 Lane 保持连续");
        assertEquals(after.nextOffset(),
            admin.listConsumerGroupOffsets(fixture).partitionsToOffsetAndMetadata().get(15, TimeUnit.SECONDS)
                .get(nativePartition).offset());
        assertEquals(2, reopened.readTimeInput(actor, run).lanes().get(0).admitted());
        System.out.printf("KAFKA_MYSQL_RESTART topic=%s kafkaNext=%d laneAdmitted=%d%n",
            fixture, after.nextOffset(), after.admitted());

        try (var producer = new KafkaProducer<byte[], byte[]>(producerSettings(broker))) {
          publish(producer, fixture, lane, "sample-3");
          publish(producer, fixture, lane, "sample-4");
          publish(producer, fixture, lane, "sample-3");
          publish(producer, fixture, lane, "sample-after-conflict");
        }
        var attempts = new ArrayList<Integer>();
        try (var adapter = new KafkaIngressConsumer(new KafkaConsumer<>(consumerSettings(broker, fixture)), admin, fixture,
            () -> reopened.readKafkaIngress(actor, run), (partition, expected, records) -> {
              attempts.add(records.size());
              return reopened.acceptKafkaBatch(actor, run, partition, expected, records);
            })) {
          assertThrows(RunStartException.class, () -> pollUntil(adapter, 8));
        }
        var prefix = reopened.readKafkaIngress(actor, run).get(0);
        assertEquals(after.nextOffset() + 2, prefix.nextOffset());
        assertEquals(4, prefix.admitted());
        assertEquals(4, reopened.readTimeInput(actor, run).lanes().get(0).admitted());
        assertEquals(prefix.nextOffset(), admin.listConsumerGroupOffsets(fixture).partitionsToOffsetAndMetadata()
            .get(15, TimeUnit.SECONDS).get(nativePartition).offset());
        assertEquals(List.of(4, 2), attempts, "失败批次之后只需一个独立事务接管已验证的合法前缀");
        System.out.printf("KAFKA_MYSQL_BATCH_PREFIX attempts=%s kafkaNext=%d laneAdmitted=%d%n",
            attempts, prefix.nextOffset(), prefix.admitted());
      } finally {
        if (Boolean.getBoolean("kafka.fixture.delete-topics")) {
          admin.deleteTopics(List.of(fixture)).all().get(15, TimeUnit.SECONDS);
        }
      }
    }
  }

  private static void pollUntil(KafkaIngressConsumer adapter, int expected) {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    int admitted = 0;
    while (admitted < expected && System.nanoTime() < deadline) admitted += adapter.poll(Duration.ofMillis(200));
    assertEquals(expected, admitted);
  }

  private static Properties producerSettings(String broker) {
    var settings = new Properties();
    settings.put("bootstrap.servers", broker);
    settings.put("key.serializer", ByteArraySerializer.class);
    settings.put("value.serializer", ByteArraySerializer.class);
    return settings;
  }

  private static Properties consumerSettings(String broker, String group) {
    var settings = new Properties();
    settings.put("bootstrap.servers", broker);
    settings.put("group.id", group);
    settings.put("enable.auto.commit", "false");
    settings.put("auto.offset.reset", "none");
    settings.put("isolation.level", "read_committed");
    settings.put("max.poll.records", KafkaIngress.MAX_POLL_RECORDS);
    settings.put("key.deserializer", ByteArrayDeserializer.class);
    settings.put("value.deserializer", ByteArrayDeserializer.class);
    return settings;
  }

  private static void publish(KafkaProducer<byte[], byte[]> producer, String topic, InputProgress.Dependency lane,
      String eventId) throws Exception {
    var input = TimeInputExternalIT.data(lane, 1, eventId).input();
    byte[] value = ControlJson.write(KafkaIngress.Body.data(input.eventPayload())).getBytes(StandardCharsets.UTF_8);
    producer.send(new ProducerRecord<>(topic, 0, null, value)).get(15, TimeUnit.SECONDS);
  }
}
