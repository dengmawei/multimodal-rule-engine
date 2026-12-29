package io.gewu.platform.control.persistence;

import static java.util.concurrent.TimeUnit.SECONDS;

import io.gewu.platform.plan.AlarmChannel.Start;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 专属日志只读适配器。没有生产者、消费组、位点提交或授代操作，不能隔离当前写者。 */
public final class KafkaAlarmJournal {
  public record Ends(long compute, long delivery) {}
  private record End(long offset, Optional<Integer> leaderEpoch) {}

  private final Start start;
  private final TopicPartition compute;
  private final TopicPartition delivery;
  private final List<TopicPartition> logs;

  public KafkaAlarmJournal(Start start) {
    this.start = start;
    var topic = start.storage().journalTopic();
    int index = start.deliveryWriter().index() * 2;
    compute = new TopicPartition(topic, index);
    delivery = new TopicPartition(topic, index + 1);
    logs = List.of(compute, delivery);
  }

  public Ends read(Properties broker, Consumer<byte[]> frames, Consumer<byte[]> events) {
    var settings = new Properties();
    settings.putAll(broker);
    settings.setProperty("isolation.level", "read_committed");
    settings.setProperty("enable.auto.commit", "false");
    settings.setProperty("auto.offset.reset", "none");
    settings.setProperty("allow.auto.create.topics", "false");

    try (var admin = Admin.create(broker);
         var consumer = new KafkaConsumer<>(settings, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      requireBinding(admin);
      var before = ends(admin, consumer);
      long deadline = Math.min(start.until(), System.currentTimeMillis() + SECONDS.toMillis(30));
      read(consumer, compute, before.get(compute).offset(), frames, deadline);
      read(consumer, delivery, before.get(delivery).offset(), events, deadline);

      // 双分区读完后再验两边，拒绝换题、截短、未决事务或读证期间追加。
      check(before.equals(ends(admin, consumer)));
      requireBinding(admin);
      return new Ends(before.get(compute).offset(), before.get(delivery).offset());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ALARM_JOURNAL_INTERRUPTED");
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new IllegalStateException("ALARM_JOURNAL_UNAVAILABLE");
    }
  }

  /** 仅用于新运行派发前。没有授代前，不允许把旧运行的未决事务或截短日志解释为空。 */
  public void requireUnused(Properties broker) {
    var settings = new Properties();
    settings.putAll(broker);
    settings.setProperty("isolation.level", "read_committed");
    settings.setProperty("enable.auto.commit", "false");
    settings.setProperty("auto.offset.reset", "none");
    settings.setProperty("allow.auto.create.topics", "false");

    try (var admin = Admin.create(broker);
         var consumer = new KafkaConsumer<>(settings, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      requireBinding(admin);
      var partitions = new ArrayList<TopicPartition>();
      var request = new HashMap<TopicPartition, OffsetSpec>();
      for (var writer : start.writers()) {
        partitions.add(new TopicPartition(compute.topic(), writer.index() * 2));
        if (writer.deliveryEpoch() > 0) partitions.add(delivery);
      }
      for (var log : partitions) request.put(log, OffsetSpec.latest());
      var high = admin.listOffsets(request).all().get(5, SECONDS);
      var first = consumer.beginningOffsets(partitions, Duration.ofSeconds(5));
      var stable = consumer.endOffsets(partitions, Duration.ofSeconds(5));
      for (var log : partitions)
        check(first.get(log) == 0 && stable.get(log) == 0 && high.get(log).offset() == 0);
      requireBinding(admin);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ALARM_JOURNAL_INTERRUPTED");
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new IllegalStateException("ALARM_JOURNAL_UNAVAILABLE");
    }
  }

  private void requireBinding(Admin admin) throws InterruptedException, ExecutionException, TimeoutException {
    var storage = start.storage();
    check(storage.clusterId().equals(admin.describeCluster().clusterId().get(5, SECONDS)));
    var topics = admin.describeTopics(List.of(storage.sourceTopic(), compute.topic()))
        .allTopicNames().get(5, SECONDS);
    var source = topics.get(storage.sourceTopic());
    var journal = topics.get(compute.topic());
    check(!source.topicId().equals(Uuid.ZERO_UUID) && start.sourceTopicId().equals(source.topicId().toString())
        && source.partitions().stream().anyMatch(p -> p.partition() == storage.sourcePartition())
        && !journal.topicId().equals(Uuid.ZERO_UUID) && storage.journalId().equals(journal.topicId().toString())
        && journal.partitions().size() > delivery.partition());

    var topic = new ConfigResource(ConfigResource.Type.TOPIC, compute.topic());
    var config = admin.describeConfigs(List.of(topic)).all().get(5, SECONDS).get(topic);
    check("delete".equals(config.get("cleanup.policy").value())
        && "-1".equals(config.get("retention.ms").value()) && "-1".equals(config.get("retention.bytes").value()));
  }

  /** 高水位由管理端独立取得，必须与已提交消费者的稳定末端相等。空轮询不是前缀结束。 */
  private Map<TopicPartition, End> ends(Admin admin, KafkaConsumer<byte[], byte[]> consumer)
      throws InterruptedException, ExecutionException, TimeoutException {
    var high = admin.listOffsets(Map.of(compute, OffsetSpec.latest(), delivery, OffsetSpec.latest()))
        .all().get(5, SECONDS);
    var first = consumer.beginningOffsets(logs);
    var stable = consumer.endOffsets(logs);
    var result = new HashMap<TopicPartition, End>();
    for (var log : logs) {
      var last = high.get(log);
      check(first.get(log) == 0 && last.offset() > 0 && stable.get(log) == last.offset());
      result.put(log, new End(last.offset(), last.leaderEpoch()));
    }
    return result;
  }

  private static void read(KafkaConsumer<byte[], byte[]> consumer, TopicPartition log, long end,
                           Consumer<byte[]> accept, long deadline) {
    consumer.assign(List.of(log));
    consumer.seek(log, 0);
    long last = -1;
    while (consumer.position(log) < end) {
      check(System.currentTimeMillis() < deadline);
      for (var row : consumer.poll(Duration.ofMillis(200))) {
        // 中止事务和控制标记会占用物理 offset，业务连续性由两条原链分别校验。
        check(row.topic().equals(log.topic()) && row.partition() == log.partition()
            && row.offset() > last && row.offset() < end && row.key() == null
            && row.value() != null && row.value().length <= WorkerPreparationCodec.MAX_BYTES);
        accept.accept(row.value());
        last = row.offset();
      }
    }
    check(last >= 0 && consumer.position(log) == end);
  }

  private static void check(boolean valid) {
    if (!valid) throw new IllegalStateException("ALARM_JOURNAL_UNPROVEN");
  }
}
