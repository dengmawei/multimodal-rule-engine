package io.gewu.platform.worker.ingress.backup;

import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.BackupObservation.State;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 备份仅持有本来源的 Kafka 组和归档端。计算会话的建立、暂停和释放不影响这里的进度。 */
public final class KafkaRawBackup implements Runnable {
  private static final Logger LOG = LoggerFactory.getLogger(KafkaRawBackup.class);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private final Source source;
  private final String topic;
  private final Map<String, Object> broker;
  private final RawArchive archive;

  // 只有消费线程写入。查询取同一份不可变快照，重试和冲突不能覆盖已确认的提交时间。
  private record Progress(State state, Long committedAt) {}
  private volatile Progress progress = new Progress(State.ENABLED, null);

  public BackupObservation observe(BackupObservation.Query query) {
    if (!source.spaceId().value().equals(query.spaceId())
        || !source.sourceInstanceId().value().equals(query.sourceInstanceId())) throw new SecurityException();
    var current = progress;
    return new BackupObservation(query, current.state(), System.currentTimeMillis(), current.committedAt());
  }

  public KafkaRawBackup(Source source, String topic, Map<String, Object> broker,
      URI origin, String database, String user, String password) {
    this(source, topic, broker, new ClickHouseArchive(source, origin, database, user, password));
  }

  KafkaRawBackup(Source source, String topic, Map<String, Object> broker, RawArchive archive) {
    if (!topic.matches("[A-Za-z0-9._-]{1,249}") || topic.equals(".") || topic.equals("..")
        || !source.sourceInstanceId().value().matches("kafka\\.[A-Za-z0-9_-]{1,90}\\.[A-Za-z0-9_-]{22}"))
      throw new IllegalArgumentException("INVALID_RAW_SOURCE");

    this.source = source;
    this.topic = topic;
    this.broker = Map.copyOf(broker);
    this.archive = archive;
  }

  // 长度前缀使含分隔符的空间名也能唯一确定组名。组名不可由运行或凭据文件指定。
  public static String groupId(Source source) {
    var space = source.spaceId().value();
    return "gewu-raw-" + space.length() + "-" + space + "-" + source.sourceInstanceId().value();
  }

  Map<String, Object> settings() {
    var config = new HashMap<>(broker);
    config.put("group.id", groupId(source));
    config.put("enable.auto.commit", false);
    config.put("allow.auto.create.topics", false);
    config.put("auto.offset.reset", "none");
    config.put("isolation.level", "read_committed");
    config.put("max.poll.records", 64);
    config.put("fetch.max.bytes", 4 * 1024 * 1024);
    return config;
  }

  @Override public void run() {
    while (!Thread.currentThread().isInterrupted()) {
      try (var admin = Admin.create(broker);
           var consumer = new KafkaConsumer<>(settings(), new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
        consume(admin, consumer);
      } catch (RawArchive.Conflict conflict) {
        progress = new Progress(State.CONFLICT, progress.committedAt());
        LOG.error("RAW_BACKUP_STOPPED group={} {}", groupId(source), conflict.getMessage());
        return;
      } catch (RuntimeException failure) {
        // poll 已移动本地游标。写入或提交结果未知时销毁会话，由组位点和持久化原文共同决定重读。
        if (Thread.currentThread().isInterrupted()) return;
        progress = new Progress(State.RETRYING, progress.committedAt());
        var code = failure.getMessage();
        LOG.warn("RAW_BACKUP_RETRY group={} cause={}", groupId(source),
            code != null && code.matches("(RAW|SOURCE)_[A-Z_]+") ? code : failure.getClass().getSimpleName());
        try {
          Thread.sleep(3000);
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  /** 一个消费会话只使用本次分配的组位点。核账或提交失败直接退出，由外层关闭客户端后重开。 */
  void consume(Admin admin, Consumer<byte[], byte[]> consumer) {
    requireOrigin(admin);
    subscribe(consumer);
    while (!Thread.currentThread().isInterrupted()) {
      var records = consumer.poll(Duration.ofSeconds(1));
      if (records.isEmpty()) continue;

      requireOrigin(admin);
      store(records);
      requireOrigin(admin);

      var confirmed = confirmedOffsets(records);
      consumer.commitSync(confirmed, TIMEOUT);
      progress = new Progress(State.ENABLED, System.currentTimeMillis());
      LOG.debug("RAW_BACKUP_COMMITTED group={} next={}", groupId(source), confirmed);
    }
  }

  // Kafka 还会返回未取到数据的分区游标。只提交实际保存的最后一条之后的位置。
  static Map<TopicPartition, OffsetAndMetadata> confirmedOffsets(ConsumerRecords<byte[], byte[]> records) {
    var confirmed = new HashMap<TopicPartition, OffsetAndMetadata>();
    for (var partition : records.partitions()) {
      var rows = records.records(partition);
      if (rows.isEmpty()) continue;
      var last = rows.get(rows.size() - 1);
      confirmed.put(partition, new OffsetAndMetadata(Math.addExact(last.offset(), 1), last.leaderEpoch(), ""));
    }
    return confirmed;
  }

  private void requireOrigin(Admin admin) {
    if (!source.sourceInstanceId().equals(KafkaPointReader.sourceIdentity(admin, topic)))
      throw new IllegalStateException("SOURCE_INSTANCE_CHANGED");
  }

  private void subscribe(Consumer<byte[], byte[]> consumer) {
    consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
      @Override public void onPartitionsRevoked(Collection<TopicPartition> partitions) {}

      @Override public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
        if (partitions.isEmpty()) return;
        var committed = consumer.committed(Set.copyOf(partitions), TIMEOUT);
        // 新组、新分区从 0 开始。历史已被清理时拒绝自动跳到新起点，需运维核账后显式置位。
        for (var partition : partitions) {
          var next = committed.get(partition);
          consumer.seek(partition, next == null ? 0 : next.offset());
        }
      }
    });
  }

  void store(ConsumerRecords<byte[], byte[]> records) {
    var batch = new LinkedHashMap<Offset, String>();
    for (var record : records) {
      if (!topic.equals(record.topic())) throw new SecurityException("RAW_TOPIC_MISMATCH");
      var key = new Offset(source, record.partition(), record.offset());
      var value = record.value() == null ? "\\N" : Base64.getEncoder().encodeToString(record.value());
      var previous = batch.putIfAbsent(key, value);
      if (previous != null && !previous.equals(value)) throw new RawArchive.Conflict(key);
    }
    archive.save(batch);
  }
}
