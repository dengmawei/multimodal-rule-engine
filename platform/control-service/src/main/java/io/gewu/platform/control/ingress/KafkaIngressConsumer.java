package io.gewu.platform.control.ingress;

import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.SampleRound;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;

/** 在单个消费线程内拉取，只有当前分区的接管事务完成后才确认 broker 位点。 */
public final class KafkaIngressConsumer implements AutoCloseable {
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private final Consumer<byte[], byte[]> consumer;
  private final Admin admin;
  private final String topic;
  private final Supplier<List<KafkaIngress.Cursor>> persisted;
  private final Admission admission;
  private final Map<TopicPartition, KafkaIngress.Cursor> assigned = new HashMap<>();
  private boolean confirmationOnly;

  @FunctionalInterface
  public interface Admission {
    KafkaIngress.AcceptedBatch accept(KafkaIngress.Partition partition, long expectedNextOffset,
        List<KafkaIngress.PolledRecord> records);
  }

  public KafkaIngressConsumer(Consumer<byte[], byte[]> consumer, Admin admin, String topic,
      Supplier<List<KafkaIngress.Cursor>> persisted, Admission admission) {
    this.consumer = consumer;
    this.admin = admin;
    this.topic = topic;
    this.persisted = persisted;
    this.admission = admission;
    consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
      @Override
      public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        partitions.forEach(assigned::remove);
      }

      @Override
      public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
        if (confirmationOnly) consumer.pause(partitions);
        else restore(Set.copyOf(partitions));
      }
    });
  }

  public int poll(Duration timeout) {
    if (confirmationOnly) throw new IllegalStateException("KAFKA_SOURCE_ADMISSION_DISABLED");
    var records = consumer.poll(timeout);
    if (records.isEmpty()) return 0;
    int newRecords = 0;
    try {
      // 获得数据后再核对 Topic 的原生身份。按名称重新创建的 Topic 不能接续旧运行。
      verifyTopic();
      var committed = new HashMap<TopicPartition, OffsetAndMetadata>();
      for (var partition : records.partitions()) {
        var batch = new ArrayList<KafkaIngress.PolledRecord>();
        RunStartException malformed = null;
        for (var record : records.records(partition)) {
          try {
            batch.add(new KafkaIngress.PolledRecord(record.offset(), record.leaderEpoch().orElse(null), input(record.value())));
          } catch (RunStartException invalid) {
            malformed = invalid;
            break;
          }
        }
        if (!batch.isEmpty()) newRecords += admit(partition, batch);
        if (malformed != null) throw malformed;
        committed.put(partition, kafkaOffset(requireAssigned(partition)));
      }

      // 正常拉取只提交事务已经确认的分区位置。
      consumer.commitSync(committed, REQUEST_TIMEOUT);
      return newRecords;
    } catch (RuntimeException failure) {
      try {
        // 一次 poll 可在触及额度前已提交多条接管事务。先重新读取持久位置，补交安全前缀并回到未接管处。
        restore(consumer.assignment());
      } catch (RuntimeException unavailable) {
        // 重同步失败时当前 consumer 可能已经越过未接管位置。让宿主关闭并重新建立原绑定。
        failure.addSuppressed(unavailable);
        throw new IllegalStateException("KAFKA_SOURCE_CHECKPOINT_RESTORE_FAILED", failure);
      }
      throw failure;
    }
  }

  public boolean reconcileAcceptedPrefix(Duration timeout) {
    // 终态只加入原消费组补交持久位点。分区在每次分配时暂停，后续消息仍由 Kafka 保管。
    confirmationOnly = true;
    consumer.pause(consumer.assignment());
    consumer.poll(timeout);
    var partitions = consumer.assignment();
    if (partitions.isEmpty()) return false;

    var remaining = restore(partitions);
    remaining.keySet().removeAll(partitions);
    if (remaining.isEmpty()) return true;

    // 多个消费者短暂共存时，只更新自己持有的分区，读回其他持有者的确认位置。
    var brokerOffsets = consumer.committed(remaining.keySet(), REQUEST_TIMEOUT);
    for (var entry : remaining.entrySet()) {
      var offset = brokerOffsets.get(entry.getKey());
      var cursor = entry.getValue();
      if (offset != null && offset.offset() > cursor.nextOffset()) throw reject("KAFKA_SOURCE_CHECKPOINT_NOT_AVAILABLE");
      if (needsConfirmation(cursor, offset)) return false;
    }
    return true;
  }

  private int admit(TopicPartition partition, List<KafkaIngress.PolledRecord> batch) {
    try {
      return admitOnce(partition, batch);
    } catch (KafkaIngress.BatchRejected rejected) {
      int prefixLength = rejected.prefixLength();
      if (prefixLength < 0 || prefixLength >= batch.size()) {
        throw new IllegalStateException("KAFKA_SOURCE_REJECTION_POSITION_INVALID", rejected);
      }
      // 原事务已回滚。合法前缀重新提交一次，拒绝位置及后缀继续由 broker 保管。
      if (prefixLength > 0) {
        try {
          admitOnce(partition, batch.subList(0, prefixLength));
        } catch (KafkaIngress.BatchRejected changed) {
          // 两次事务之间条件可能变化。让外层查回持久位置，下一轮重新拉取。
          throw changed.reason();
        }
      }
      throw rejected.reason();
    }
  }

  private int admitOnce(TopicPartition partition, List<KafkaIngress.PolledRecord> records) {
    var cursor = requireAssigned(partition);
    var result = admission.accept(cursor.partition(), cursor.nextOffset(), records);
    var checkpoint = result.checkpoint();
    if (!checkpoint.partition().equals(cursor.partition())
        || checkpoint.nextOffset() <= records.get(records.size() - 1).offset()
        || checkpoint.nextOffset() < cursor.nextOffset()
        || result.admitted() < 0 || result.admitted() > records.size()
        || checkpoint.admitted() - cursor.admitted() < result.admitted()) {
      throw new IllegalStateException("KAFKA_SOURCE_ADMISSION_PROOF_INVALID");
    }
    assigned.put(partition, checkpoint);
    return result.admitted();
  }

  public void wakeup() {
    consumer.wakeup();
  }

  @Override
  public void close() {
    // Admin 可以由多个当前候选使用。调度宿主负责释放它。
    consumer.close(REQUEST_TIMEOUT);
  }

  public static List<KafkaIngress.Partition> describe(Admin admin, String topic) {
    try {
      var description = admin.describeTopics(List.of(topic)).allTopicNames().get(5, TimeUnit.SECONDS).get(topic);
      var cluster = admin.describeCluster().clusterId().get(5, TimeUnit.SECONDS);
      if (description == null || description.topicId().equals(Uuid.ZERO_UUID) || cluster == null) {
        throw reject("KAFKA_SOURCE_NATIVE_IDENTITY_UNAVAILABLE");
      }
      return description.partitions().stream()
          .map(info -> new KafkaIngress.Partition(cluster, description.topicId().toString(), topic, info.partition()))
          .toList();
    } catch (InterruptedException stop) {
      Thread.currentThread().interrupt();
      throw new RunStartException("KAFKA_SOURCE_METADATA_INTERRUPTED", 503);
    } catch (ExecutionException | TimeoutException unavailable) {
      // 不记录 broker 地址、配置或载荷。调用方必须保持原检查点。
      throw new RunStartException("KAFKA_SOURCE_METADATA_UNAVAILABLE", 503);
    }
  }

  private Map<TopicPartition, KafkaIngress.Cursor> restore(Set<TopicPartition> partitions) {
    var cursors = new HashMap<TopicPartition, KafkaIngress.Cursor>();
    if (partitions.isEmpty()) return cursors;
    for (var cursor : persisted.get()) {
      var source = cursor.partition();
      cursors.put(new TopicPartition(source.topic(), source.number()), cursor);
    }
    var brokerOffsets = consumer.committed(partitions, REQUEST_TIMEOUT);
    var beginnings = consumer.beginningOffsets(partitions, REQUEST_TIMEOUT);
    var ends = consumer.endOffsets(partitions, REQUEST_TIMEOUT);
    var recoveredOffsets = new HashMap<TopicPartition, OffsetAndMetadata>();
    for (var partition : partitions) {
      var cursor = cursors.get(partition);
      var brokerOffset = brokerOffsets.get(partition);
      if (cursor == null || (brokerOffset != null && brokerOffset.offset() > cursor.nextOffset())) {
        throw reject("KAFKA_SOURCE_CHECKPOINT_NOT_AVAILABLE");
      }
      boolean needsConfirmation = needsConfirmation(cursor, brokerOffset);
      if ((!confirmationOnly || needsConfirmation)
          && (cursor.nextOffset() < beginnings.get(partition) || cursor.nextOffset() > ends.get(partition))) {
        throw reject("KAFKA_SOURCE_OFFSET_OUTSIDE_REPLAY_RANGE");
      }
      assigned.put(partition, cursor);
      if (!confirmationOnly) consumer.seek(partition, kafkaOffset(cursor));
      if (needsConfirmation) recoveredOffsets.put(partition, kafkaOffset(cursor));
    }
    verifyTopic();
    // 即使没有新输入，也可以按已持久接管的前缀补交 broker 确认。
    if (!recoveredOffsets.isEmpty()) consumer.commitSync(recoveredOffsets, REQUEST_TIMEOUT);
    return cursors;
  }

  private static boolean needsConfirmation(KafkaIngress.Cursor cursor, OffsetAndMetadata brokerOffset) {
    return cursor.admitted() > 0 && (brokerOffset == null || brokerOffset.offset() < cursor.nextOffset());
  }

  private void verifyTopic() {
    var actual = describe(admin, topic);
    if (assigned.values().stream().anyMatch(cursor -> !actual.contains(cursor.partition()))) {
      throw reject("KAFKA_SOURCE_PARTITION_CHANGED");
    }
  }

  private KafkaIngress.Cursor requireAssigned(TopicPartition partition) {
    var cursor = assigned.get(partition);
    if (cursor == null) throw reject("KAFKA_SOURCE_PARTITION_NOT_BOUND");
    return cursor;
  }

  private static OffsetAndMetadata kafkaOffset(KafkaIngress.Cursor cursor) {
    return new OffsetAndMetadata(cursor.nextOffset(), Optional.ofNullable(cursor.leaderEpoch()), "");
  }

  private static KafkaIngress.Body input(byte[] value) {
    if (value == null || value.length > 6 * SampleRound.MAX_EVENT_BYTES + 4096) {
      throw new RunStartException("KAFKA_SOURCE_VALUE_SIZE_INVALID", 400);
    }
    try {
      return ControlJson.read(value, KafkaIngress.Body.class);
    } catch (RuntimeException invalid) {
      throw new RunStartException("KAFKA_SOURCE_VALUE_INVALID", 400);
    }
  }

  private static RunStartException reject(String code) {
    return new RunStartException(code, 409);
  }
}
