package io.gewu.platform.control.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.gewu.platform.control.application.PartitionCoordinator.Entry;
import io.gewu.platform.control.application.PartitionCoordinator.Journal;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/** 控制服务独占事务凭据。一个不可重建、禁止压缩和过期的物理分区只绑定一个逻辑分区。 */
public final class KafkaPartitionJournal implements Journal {
  private final Map<String, Object> settings;
  private final TopicPartition log;
  private final String cluster;
  private final Uuid topicId;
  private KafkaProducer<byte[], byte[]> producer;

  public KafkaPartitionJournal(Map<String, Object> settings, TopicPartition log, String cluster, Uuid topicId) {
    this.settings = Map.copyOf(settings);
    this.log = Objects.requireNonNull(log);
    this.cluster = Objects.requireNonNull(cluster);
    this.topicId = Objects.requireNonNull(topicId);
    if (topicId.equals(Uuid.ZERO_UUID)) throw new IllegalArgumentException("PARTITION_TOPIC_REQUIRED");
  }

  @Override public void recover(Consumer<Entry> reader) {
    if (producer != null) throw new IllegalStateException("PARTITION_ALREADY_OPEN");
    try (var admin = Admin.create(settings)) {
      verifyBinding(admin);

      // 固定事务身份跨控制进程复用。先隔离旧生产者并结清旧事务，再冻结高水位。
      var config = new HashMap<>(settings);
      config.put("transactional.id", "partition-" + topicId + "-" + log.partition());
      config.put("enable.idempotence", true);
      config.put("acks", "all");
      producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
      producer.initTransactions();

      long end = admin.listOffsets(Map.of(log, OffsetSpec.latest())).partitionResult(log).get(30, SECONDS).offset();
      readPrefix(end, reader);
      verifyBinding(admin);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("PARTITION_RECOVERY_INTERRUPTED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("PARTITION_RECOVERY_UNAVAILABLE", failure);
    }
  }

  private void verifyBinding(Admin admin) throws InterruptedException, ExecutionException, TimeoutException {
    if (!cluster.equals(admin.describeCluster().clusterId().get(15, SECONDS))
        || !topicId.equals(admin.describeTopics(List.of(log.topic())).topicNameValues()
            .get(log.topic()).get(15, SECONDS).topicId())) {
      throw new IllegalStateException("PARTITION_LOG_REPLACED");
    }
  }

  private void readPrefix(long end, Consumer<Entry> reader) {
    var config = new HashMap<>(settings);
    config.put("isolation.level", "read_committed");
    config.put("enable.auto.commit", false);
    config.put("auto.offset.reset", "none");
    config.put("allow.auto.create.topics", false);

    try (var consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      var logs = List.of(log);
      if (consumer.beginningOffsets(logs).get(log) != 0) throw new IllegalStateException("PARTITION_PREFIX_LOST");
      consumer.assign(logs);
      consumer.seek(log, 0);

      // 空 poll 或暂时较小的稳定末端均不证明缺失。控制标记和中止帧占用 offset，但不推进业务序号。
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (consumer.position(log) < end) {
        if (System.nanoTime() >= deadline) throw new IllegalStateException("PARTITION_PREFIX_UNSTABLE");
        for (var record : consumer.poll(Duration.ofMillis(200))) {
          if (record.offset() >= end) throw new IllegalStateException("PARTITION_LOG_CHANGED");
          reader.accept(WorkerPreparationCodec.read(record.value(), Entry.class));
        }
      }
    }
  }

  @Override public void append(Entry entry, Runnable beforeCommit) {
    byte[] bytes = WorkerPreparationCodec.write(entry).getBytes(UTF_8);
    // 写入前保证整条记录可由同版本恢复，包含编码长度及所有摘要校验。
    if (!entry.equals(WorkerPreparationCodec.read(bytes, Entry.class))) {
      throw new IllegalArgumentException("PARTITION_ENCODING_MISMATCH");
    }

    producer.beginTransaction();
    try {
      producer.send(new ProducerRecord<>(log.topic(), log.partition(), null, bytes)).get(30, SECONDS);
      beforeCommit.run();
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("PARTITION_WRITE_INTERRUPTED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("PARTITION_WRITE_UNCERTAIN", failure);
    } catch (RuntimeException failure) {
      try {
        producer.abortTransaction();
      } catch (RuntimeException abort) {
        failure.addSuppressed(abort);
      }
      throw failure;
    }

    // 提交调用后即使抛出超时也不能再推断中止。宿主须重开并按原引用查证。
    producer.commitTransaction();
  }

  @Override public void close() {
    if (producer != null) producer.close(Duration.ofSeconds(5));
  }
}
