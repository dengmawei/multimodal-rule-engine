package io.gewu.platform.worker.delivery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.commit.DeliveryJournal.Responsibility;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.*;
import org.apache.kafka.common.utils.Utils;

/**
 * 外部 Kafka 写入证明。仅用于受控写入、可回读的目标主题，消费者按 effectId 去重。
 * 独立于平台事务，不能以生产者幂等或目标写入位置证明下游业务已处理。
 */
public final class KafkaTarget implements DeliveryEndpoint, AutoCloseable {
  public record Destination(String clusterId, Uuid topicId, String topic, int partitions) {
    public Destination {
      if (clusterId.isBlank() || Uuid.ZERO_UUID.equals(Objects.requireNonNull(topicId))
          || topic.isBlank() || partitions < 1)
        throw new IllegalArgumentException("DELIVERY_DESTINATION_INVALID");
      // 规范回执必须完整容纳于 v2 Identity，超长绑定在装配时拒绝，不能写出后截断。
      receipt(clusterId, topicId, topic, partitions - 1, Long.MAX_VALUE);
    }

    private static Identity receipt(String cluster, Uuid id, String topic, int partition, long offset) {
      return new Identity("kafka:" + cluster + ":" + id + ":" + topic + ":" + partition + ":" + offset);
    }
  }

  private final ResultDelivery.Target target;
  private final Destination destination;
  private final Map<String, Object> settings;
  private final Admin admin;
  private final KafkaProducer<byte[], byte[]> producer;
  private final Map<Identity, Long> cursors = new ConcurrentHashMap<>();

  public KafkaTarget(ResultDelivery.Target target, Destination destination, Map<String, Object> settings) {
    this.target = Objects.requireNonNull(target);
    this.destination = Objects.requireNonNull(destination);
    this.settings = Map.copyOf(settings);
    if (settings.containsKey("transactional.id") || settings.containsKey("interceptor.classes"))
      throw new IllegalArgumentException("DELIVERY_EXTERNAL_CLIENT_REQUIRED");

    var config = new HashMap<>(settings);
    config.put("enable.idempotence", true);
    config.put("acks", "all");
    config.put("max.block.ms", 10000);
    config.put("request.timeout.ms", 10000);
    config.put("delivery.timeout.ms", 30000);
    admin = Admin.create(settings);
    try {
      producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
    } catch (RuntimeException failure) {
      admin.close();
      throw failure;
    }
  }

  @Override public ResultDelivery.Target target() { return target; }
  public Destination destination() { return destination; }

  private void verify() throws InterruptedException, ExecutionException, TimeoutException {
    var topic = destination.topic;
    var cluster = admin.describeCluster().clusterId().get(10, SECONDS);
    var metadata = admin.describeTopics(List.of(topic)).allTopicNames().get(10, SECONDS).get(topic);
    if (!destination.clusterId.equals(cluster) || !destination.topicId.equals(metadata.topicId())
        || metadata.partitions().size() != destination.partitions)
      throw new IllegalStateException("DELIVERY_DESTINATION_CHANGED");
  }

  private byte[] key(Responsibility item, RuntimeDelivery attempt) {
    if (!target.targetId().equals(item.binding().targetId())
        || !target.bindingVersion().equals(item.binding().bindingVersion())
        || !item.target().equals(attempt.target()) || !item.effectId().equals(attempt.effectId()))
      throw new IllegalArgumentException("DELIVERY_REQUEST_MISMATCH");
    return (item.key().domain().value() + "/" + item.key().value().value()).getBytes(UTF_8);
  }

  private int partition(byte[] key) {
    return Utils.toPositive(Utils.murmur2(key)) % destination.partitions;
  }

  private Evidence proof(int partition, long offset) {
    var receipt = Destination.receipt(destination.clusterId, destination.topicId,
        destination.topic, partition, offset);
    return new Evidence(Finding.CONFIRMED, receipt);
  }

  @Override public Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] payload,
                                  Runnable authorize) {
    var key = key(item, attempt);
    item.target().requirePayload(payload);
    int partition = partition(key);
    var record = new ProducerRecord<>(destination.topic, partition, key, payload);
    record.headers().add("effectId", attempt.effectId().value().getBytes(UTF_8))
        .add("attemptId", attempt.attemptId().value().getBytes(UTF_8))
        .add("payloadDigest", attempt.target().payloadDigest().value().getBytes(UTF_8));

    try {
      authorize.run();
      verify();
      authorize.run();
      var ack = producer.send(record).get(30, SECONDS);
      if (!ack.hasOffset() || ack.partition() != partition || !destination.topic.equals(ack.topic()))
        return new Evidence(Finding.CONFLICT, null);

      verify();
      return proof(partition, ack.offset());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new Evidence(Finding.UNKNOWN, null);
    } catch (ExecutionException | TimeoutException failure) {
      return new Evidence(Finding.UNKNOWN, null);
    }
  }

  /** 每次最多检查一页。游标只是查找加速，重启从可读起点重查，缺口、超时和未命中永不产生否定证明。 */
  @Override public Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
    var key = key(item, attempt);
    var log = new TopicPartition(destination.topic, partition(key));
    var config = new HashMap<>(settings);
    config.put("enable.auto.commit", false);
    config.put("allow.auto.create.topics", false);
    config.put("isolation.level", "read_committed");
    config.put("auto.offset.reset", "none");
    config.put("max.poll.records", 256);
    config.put("default.api.timeout.ms", 10000);

    authorize.run();
    try (var consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      verify();
      authorize.run();
      consumer.assign(List.of(log));
      long first = consumer.beginningOffsets(List.of(log)).get(log);
      long cursor = cursors.getOrDefault(attempt.attemptId(), first);
      consumer.seek(log, Math.max(first, cursor));
      for (var record : consumer.poll(Duration.ofSeconds(2))) {
        if (!matches(record.headers(), "attemptId", attempt.attemptId().value())) continue;

        if (!matches(record.headers(), "effectId", attempt.effectId().value())
            || !matches(record.headers(), "payloadDigest", item.target().payloadDigest().value())
            || !Arrays.equals(record.key(), key) || record.value() == null
            || !PackageDigest.ofBytes(record.value()).equals(item.target().payloadDigest()))
          return new Evidence(Finding.CONFLICT, null);

        verify();
        cursors.remove(attempt.attemptId());
        return proof(log.partition(), record.offset());
      }
      cursors.put(attempt.attemptId(), consumer.position(log));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException unavailable) {
      // 仍保留原尝试，不把不可用记成已确认。
    }
    return new Evidence(Finding.UNKNOWN, null);
  }

  private static boolean matches(Headers headers, String name, String expected) {
    var values = headers.headers(name).iterator();
    return values.hasNext() && Arrays.equals(values.next().value(), expected.getBytes(UTF_8))
        && !values.hasNext();
  }

  @Override public void close() {
    try {
      producer.close();
    } finally {
      admin.close();
    }
  }
}
