package io.gewu.platform.control.ingress;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.RunStartException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 管理面按请求抽样，单机执行器可独占复用连接。两者都不加入组、不提交进度。 */
public final class KafkaAcquisitionSource {
  public record Origin(String topic, String clusterId, String topicId, List<Integer> partitions) {
    public String sourceInstanceId() {
      return new Identity("kafka." + clusterId + "." + topicId).value();
    }

    void require(String expected) {
      if (!sourceInstanceId().equals(expected)) throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);
    }
  }

  public record Sample(int partition, String position, String rawJson) {}

  private final Properties broker = new Properties();
  private final Set<String> topics;

  public KafkaAcquisitionSource(Properties broker, Set<String> topics) {
    this.broker.putAll(broker);
    this.topics = Set.copyOf(topics);
    if (topics.isEmpty() || topics.stream().anyMatch(t -> !t.matches("[a-zA-Z0-9._-]{1,249}")
        || t.equals(".") || t.equals(".."))) throw new IllegalArgumentException("INVALID_KAFKA_TOPIC");
  }

  public List<String> topics() {
    return topics.stream().sorted().toList();
  }

  public Origin inspect(String topic) {
    if (!topics.contains(topic)) throw new SecurityException();
    try (var admin = Admin.create(broker)) {
      return metadata(admin, topic);
    } catch (org.apache.kafka.common.KafkaException unavailable) {
      throw new RunStartException("SOURCE_UNAVAILABLE", 503);
    }
  }

  private static Origin metadata(Admin admin, String topic) {
    try {
      String cluster = admin.describeCluster().clusterId().get(5, TimeUnit.SECONDS);
      var info = admin.describeTopics(List.of(topic)).allTopicNames().get(5, TimeUnit.SECONDS).get(topic);
      if (cluster == null || !cluster.matches("[a-zA-Z0-9_-]{1,90}") || info == null
          || info.topicId() == null || Uuid.ZERO_UUID.equals(info.topicId()))
        throw new RunStartException("SOURCE_IDENTITY_UNAVAILABLE", 503);

      return new Origin(topic, cluster, info.topicId().toString(),
          info.partitions().stream().map(p -> p.partition()).sorted().toList());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new RunStartException("SOURCE_INTERRUPTED", 503);
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new RunStartException("SOURCE_UNAVAILABLE", 503);
    }
  }

  /** 分区、位置均来自 Kafka 回执。事务标记、已中止交易可能造成位置不连续。 */
  public List<Sample> sample(String topic, String expected, int partition, long start, int limit) {
    validate(topic, partition, start, limit);
    try (var reader = open(limit)) {
      return reader.sample(topic, expected, partition, start);
    }
  }

  private void validate(String topic, int partition, long start, int limit) {
    if (!topics.contains(topic)) throw new SecurityException();
    if (partition < 0 || start < 0 || limit < 1 || limit > 32)
      throw new RunStartException("INVALID_SAMPLE_RANGE", 400);
  }

  public Reader open(int limit) {
    if (limit < 1 || limit > 32) throw new RunStartException("INVALID_SAMPLE_RANGE", 400);
    try {
      return new Reader(limit);
    } catch (org.apache.kafka.common.KafkaException unavailable) {
      throw new RunStartException("SOURCE_UNAVAILABLE", 503);
    }
  }

  /** 只允许串行驱动持有。每批按日志游标重新定位，不能沿用其他规则或上次预取的位置。 */
  public final class Reader implements AutoCloseable {
    private final Admin admin;
    private final KafkaConsumer<byte[], byte[]> consumer;
    private final int limit;

    private Reader(int limit) {
      this.limit = limit;
      admin = Admin.create(broker);
      try {
        consumer = createConsumer(limit);
      } catch (RuntimeException failure) {
        admin.close();
        throw failure;
      }
    }

    public Origin inspect(String topic) {
      if (!topics.contains(topic)) throw new SecurityException();
      return metadata(admin, topic);
    }

    public List<Sample> sample(String topic, String expected, int partition, long start) {
      validate(topic, partition, start, limit);
      return read(admin, consumer, topic, expected, partition, start, limit);
    }

    @Override public void close() {
      try (admin) {
        consumer.close();
      }
    }
  }

  private KafkaConsumer<byte[], byte[]> createConsumer(int limit) {
    var settings = new Properties();
    settings.putAll(broker);
    // 即使复用外部消费配置，手动抽样也不能携带正式消费组或静态成员身份。
    settings.remove(ConsumerConfig.GROUP_ID_CONFIG);
    settings.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
    settings.setProperty("enable.auto.commit", "false");
    settings.setProperty("allow.auto.create.topics", "false");
    settings.setProperty("isolation.level", "read_committed");
    settings.setProperty("auto.offset.reset", "none");
    settings.setProperty("max.poll.records", Integer.toString(limit));
    return new KafkaConsumer<>(settings, new ByteArrayDeserializer(), new ByteArrayDeserializer());
  }

  private static List<Sample> read(Admin admin, KafkaConsumer<byte[], byte[]> consumer,
                                   String topic, String expected, int partition, long start, int limit) {
    try {
      var origin = metadata(admin, topic);
      origin.require(expected);
      if (!origin.partitions().contains(partition)) throw new RunStartException("INVALID_PARTITION", 400);

      var tp = new TopicPartition(topic, partition);
      consumer.assign(List.of(tp));
      consumer.seek(tp, start);
      var rows = new ArrayList<Sample>();
      int size = 0;
      long end = consumer.endOffsets(List.of(tp)).get(tp);
      if (start > end) throw new RunStartException("POSITION_OUT_OF_RANGE", 409);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (rows.size() < limit && consumer.position(tp) < end) {
        if (System.nanoTime() >= deadline) throw new RunStartException("SOURCE_TIMEOUT", 503);
        for (var record : consumer.poll(Duration.ofMillis(500)).records(tp)) {
          if (rows.size() == limit || record.offset() >= end) break;
          var bytes = record.value();
          if (bytes == null) throw new RunStartException("EMPTY_RECORD", 422);
          size += bytes.length;
          if (size > 128 * 1024) throw new RunStartException("SAMPLE_LIMIT", 413);
          var raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
          rows.add(new Sample(record.partition(), Long.toString(record.offset()), raw));
        }
      }
      // 读后再次查证，重建或无法核实时丢弃整批，不能把新主题的数据挂在旧声明上。
      metadata(admin, topic).require(expected);
      return List.copyOf(rows);
    } catch (CharacterCodingException invalid) {
      throw new RunStartException("INVALID_UTF8", 422);
    } catch (OffsetOutOfRangeException stale) {
      throw new RunStartException("POSITION_OUT_OF_RANGE", 409);
    } catch (org.apache.kafka.common.KafkaException unavailable) {
      throw new RunStartException("SOURCE_UNAVAILABLE", 503);
    }
  }
}
