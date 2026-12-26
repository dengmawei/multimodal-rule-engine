package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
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
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/** 受信任宿主固定物理日志绑定。每个执行分区独占一个不可重建、不可截断的 Kafka 分区。 */
public final class KafkaBatchLog implements PartitionJournal.Log {
  public record Binding(String clusterId, Uuid topicId, TopicPartition log) {
    public Binding {
      if (clusterId.isBlank() || topicId == null || Uuid.ZERO_UUID.equals(topicId) || log.partition() < 0) {
        throw new IllegalArgumentException("JOURNAL_BINDING_INVALID");
      }
    }
  }

  private final Map<String, Object> settings;
  private final Binding binding;
  private final TopicPartition log;
  private KafkaProducer<byte[], byte[]> producer;

  KafkaBatchLog(Map<String, Object> settings, Binding binding) {
    this.settings = Map.copyOf(settings);
    this.binding = binding;
    this.log = binding.log();
  }

  /** 只接受控制面新发放的许可，重开不得重用旧代次。参数由宿主注入，无默认连接或自动建主题。 */
  public static PartitionJournal open(
      Map<String, Object> settings, Binding binding, Boundary start, Identity stateVersion,
      Permit next, PartitionJournal.Access access) {
    return new PartitionJournal(start, stateVersion, next, access, new KafkaBatchLog(settings, binding));
  }

  @Override public void fenceAndReplay(Consumer<Entry> reader) {
    try (var admin = Admin.create(settings)) {
      verifyBinding(admin);

      // 身份不含 Worker、代次或尝试号。initTransactions 终结旧事务后再冻结非隔离高水位。
      var config = new HashMap<>(settings);
      config.put("transactional.id", "worker-journal-" + binding.topicId() + "-" + log.partition());
      config.put("enable.idempotence", true);
      config.put("acks", "all");
      producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
      producer.initTransactions();

      long end = admin.listOffsets(Map.of(log, OffsetSpec.latest())).partitionResult(log).get(30, SECONDS).offset();
      readPrefix(end, reader);
      verifyBinding(admin);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("JOURNAL_RECOVERY_INTERRUPTED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("JOURNAL_RECOVERY_UNAVAILABLE", failure);
    }
  }

  private void verifyBinding(Admin admin) throws InterruptedException, ExecutionException, TimeoutException {
    if (!binding.clusterId().equals(admin.describeCluster().clusterId().get(15, SECONDS))
        || !binding.topicId().equals(admin.describeTopics(List.of(log.topic())).topicNameValues()
            .get(log.topic()).get(15, SECONDS).topicId())) {
      throw new IllegalStateException("JOURNAL_REPLACED");
    }

    var topic = new ConfigResource(ConfigResource.Type.TOPIC, log.topic());
    var config = admin.describeConfigs(List.of(topic)).all().get(15, SECONDS).get(topic);
    if (!"delete".equals(config.get("cleanup.policy").value())
        || !"-1".equals(config.get("retention.ms").value())
        || !"-1".equals(config.get("retention.bytes").value())) {
      throw new IllegalStateException("JOURNAL_RETENTION_UNSAFE");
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
      consumer.assign(logs);
      if (consumer.beginningOffsets(logs).get(log) != 0) throw new IllegalStateException("JOURNAL_PREFIX_LOST");
      consumer.seek(log, 0);

      // 不能以空轮询或当前稳定末端作为否定证据。事务标记和中止记录只占物理位置。
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (consumer.position(log) < end) {
        if (System.nanoTime() >= deadline) throw new IllegalStateException("JOURNAL_PREFIX_UNSTABLE");
        for (var record : consumer.poll(Duration.ofMillis(200))) {
          if (record.offset() >= end) throw new IllegalStateException("JOURNAL_LOG_CHANGED");
          var entry = WorkerPreparationCodec.read(record.value(), Entry.class);
          if (!Arrays.equals(record.value(), encode(entry))) throw new IllegalStateException("JOURNAL_NON_CANONICAL");
          reader.accept(entry);
        }
      }
      if (consumer.position(log) != end || consumer.beginningOffsets(logs).get(log) != 0) {
        throw new IllegalStateException("JOURNAL_PREFIX_CHANGED");
      }
    }
  }

  private static byte[] encode(Entry entry) {
    return WorkerPreparationCodec.write(entry).getBytes(UTF_8);
  }

  @Override public void append(Entry entry, Runnable recheck) {
    appendAll(List.of(entry), recheck);
  }

  /** 同轮预留或结算共用一次事务，保留每条 v1 日志的编码、顺序与换权重放语义。 */
  @Override public void appendAll(List<Entry> entries, Runnable recheck) {
    var records = new ArrayList<ProducerRecord<byte[], byte[]>>();
    for (var entry : entries) {
      var bytes = encode(entry);
      if (!entry.equals(WorkerPreparationCodec.read(bytes, Entry.class))) {
        throw new IllegalArgumentException("JOURNAL_ENCODING_MISMATCH");
      }
      records.add(new ProducerRecord<>(log.topic(), log.partition(), null, bytes));
    }

    producer.beginTransaction();
    try {
      var sends = records.stream().map(producer::send).toList();
      producer.flush();
      for (var send : sends) send.get(30, SECONDS);
      recheck.run();
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("JOURNAL_WRITE_INTERRUPTED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("JOURNAL_WRITE_UNCERTAIN", failure);
    } catch (RuntimeException failure) {
      try {
        producer.abortTransaction();
      } catch (RuntimeException abort) {
        failure.addSuppressed(abort);
      }
      throw failure;
    }

    // 决定后丢响应不能再调用 abort。调用方废弃会话并持原引用查证。
    producer.commitTransaction();
  }

  @Override public void close() {
    if (producer != null) producer.close(Duration.ofSeconds(5));
  }
}
