package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.fasterxml.jackson.annotation.JsonRawValue;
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
  public enum DeliveryEncoding { INDIVIDUAL, BLOCK }
  /** 由分区宿主在开会话时显式选择，默认保留原写法。两种方式使用同一 v1 日志和恢复入口。 */
  public enum BatchEncoding { STANDARD, REUSE_CANONICAL }
  private final BatchEncoding batchEncoding;
  private final DeliveryEncoding encoding;
  private final TopicPartition log;
  private KafkaProducer<byte[], byte[]> producer;
  // 每个物理日志由分区锁串行追加。只累计成功事务，宿主在停止写入后采集，避免逐笔输出日志。
  static final class Timing {
    long transactions, records, bytes, codecNanos, kafkaNanos, recheckNanos;
    long reserveNanos, settleNanos, combinedNanos;
  }
  final Timing computation = new Timing();
  final Timing delivery = new Timing();

  KafkaBatchLog(Map<String, Object> settings, Binding binding) {
    this(settings, binding, DeliveryEncoding.INDIVIDUAL);
  }

  KafkaBatchLog(Map<String, Object> settings, Binding binding, DeliveryEncoding encoding) {
    this(settings, binding, encoding, BatchEncoding.STANDARD);
  }

  KafkaBatchLog(Map<String, Object> settings, Binding binding, DeliveryEncoding encoding,
                BatchEncoding batchEncoding) {
    this.settings = Map.copyOf(settings);
    this.binding = binding;
    this.encoding = Objects.requireNonNull(encoding);
    this.batchEncoding = Objects.requireNonNull(batchEncoding);
    this.log = binding.log();
  }

  /** 只接受控制面新发放的许可，重开不得重用旧代次。参数由宿主注入，无默认连接或自动建主题。 */
  public static PartitionJournal open(
      Map<String, Object> settings, Binding binding, Boundary start, Identity stateVersion,
      Permit next, PartitionJournal.Access access) {
    return open(settings, binding, start, stateVersion, next, access, DeliveryEncoding.INDIVIDUAL);
  }

  /** 所有接管方升级后才可显式启用块写入。读路径始终能接管混合前缀。 */
  public static PartitionJournal open(
      Map<String, Object> settings, Binding binding, Boundary start, Identity stateVersion,
      Permit next, PartitionJournal.Access access, DeliveryEncoding encoding) {
    return open(settings, binding, start, stateVersion, next, access, encoding, BatchEncoding.STANDARD);
  }

  public static PartitionJournal open(
      Map<String, Object> settings, Binding binding, Boundary start, Identity stateVersion,
      Permit next, PartitionJournal.Access access, DeliveryEncoding encoding, BatchEncoding batchEncoding) {
    return new PartitionJournal(start, stateVersion, next, access,
        new KafkaBatchLog(settings, binding, encoding, batchEncoding));
  }

  @Override public void fenceAndReplay(Consumer<Entry> reader) {
    replayRecords(bytes -> {
      if (bytes.length > 0 && bytes[0] == '[') {
        canonical(bytes, DeliveryBlock.class).expand().forEach(reader);
      } else {
        reader.accept(canonical(bytes, Entry.class));
      }
    });
  }

  /** 计算和交付各自独占不同物理分区和生产者。只共用隔离旧写者、核验保留策略和读取事务前缀的规则。 */
  void replayRecords(Consumer<byte[]> reader) {
    readRecords(reader, true);
  }

  /** 已由宿主冻结的 v2 计算前缀。只读取已决定的事务，不取得写权或隔离正在服务的生产者。 */
  void readCommitted(Consumer<byte[]> reader) {
    readRecords(reader, false);
  }

  private void readRecords(Consumer<byte[]> reader, boolean fence) {
    long started = System.nanoTime();
    long fenced = 0;
    long prefix;
    try (var admin = Admin.create(settings)) {
      verifyBinding(admin);

      // 身份不含 Worker、代次或尝试号。initTransactions 终结旧事务后再冻结非隔离高水位。
      if (fence) {
        long opening = System.nanoTime();
        var config = new HashMap<>(settings);
        config.put("transactional.id", "worker-journal-" + binding.topicId() + "-" + log.partition());
        config.put("enable.idempotence", true);
        config.put("acks", "all");
        producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
        producer.initTransactions();
        fenced = System.nanoTime() - opening;
      }

      long end = admin.listOffsets(Map.of(log, OffsetSpec.latest())).partitionResult(log).get(30, SECONDS).offset();
      long reading = System.nanoTime();
      readPrefix(end, reader);
      prefix = System.nanoTime() - reading;
      verifyBinding(admin);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("JOURNAL_RECOVERY_INTERRUPTED", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("JOURNAL_RECOVERY_UNAVAILABLE", failure);
    }
    SamplingCost.replay(System.nanoTime() - started, fenced, prefix);
  }

  private void verifyBinding(Admin admin) throws InterruptedException, ExecutionException, TimeoutException {
    var description = admin.describeTopics(List.of(log.topic())).topicNameValues().get(log.topic()).get(15, SECONDS);
    if (!binding.clusterId().equals(admin.describeCluster().clusterId().get(15, SECONDS))
        || !binding.topicId().equals(description.topicId())
        || description.partitions().stream().noneMatch(row -> row.partition() == log.partition())) {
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

  private void readPrefix(long end, Consumer<byte[]> reader) {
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
          reader.accept(record.value());
        }
      }
      if (consumer.position(log) != end || consumer.beginningOffsets(logs).get(log) != 0) {
        throw new IllegalStateException("JOURNAL_PREFIX_CHANGED");
      }
    }
  }

  static <T> T canonical(byte[] bytes, Class<T> type) {
    var value = WorkerPreparationCodec.read(bytes, type);
    if (!Arrays.equals(bytes, encode(value))) throw new IllegalStateException("JOURNAL_NON_CANONICAL");
    return value;
  }

  private static byte[] encode(Object entry) {
    return WorkerPreparationCodec.write(entry).getBytes(UTF_8);
  }

  /** v2 原帧由 RuntimeJournal 规范编码和回读，物理日志不能与旧批或交付事件共用。 */
  void appendRuntime(byte[] bytes, Runnable recheck) {
    preparedWrite(bytes, System.nanoTime()).accept(recheck);
  }

  void appendProgress(DeliveryJournal.Event event, Runnable recheck) {
    long started = System.nanoTime();
    var bytes = encode(event);
    if (!event.equals(canonical(bytes, DeliveryJournal.Event.class)))
      throw new IllegalArgumentException("DELIVERY_ENCODING_MISMATCH");

    var record = new ProducerRecord<byte[], byte[]>(log.topic(), log.partition(), null, bytes);
    transact(List.of(record), delivery, 1, bytes.length, System.nanoTime() - started, recheck);
  }

  @Override public void append(Entry entry, Runnable recheck) {
    appendAll(List.of(entry), recheck);
  }

  @Override public Consumer<Runnable> prepare(Entry entry) {
    long started = System.nanoTime();
    var bytes = checkedBytes(entry);
    return preparedWrite(bytes, started);
  }

  // 只嵌入本次对不可变原批生成的规范 JSON，绝不接收调用方传入的 JSON 片段。
  // 计算帧不含 delivery 字段，读取仍经过 Entry 构造器重算摘要并检查完整前驱。
  private record ComputeFrame(String format, Permit writer, Boundary head, @JsonRawValue String batch) {}

  static byte[] computeBytes(PartitionBatch.Encoded encoded) {
    var ref = encoded.reference();
    return encode(new ComputeFrame(Entry.FORMAT, ref.writer(), ref.result(), encoded.json()));
  }

  @Override public PartitionJournal.Prepared prepareBatch(
      PartitionBatch batch, PartitionJournal.SubmitTiming timing) {
    if (batchEncoding == BatchEncoding.STANDARD) return PartitionJournal.Log.super.prepareBatch(batch, timing);

    var encoded = batch.encode();
    var ref = encoded.reference();
    if (timing != null) {
      timing.referenced = System.nanoTime();
      // 不再单独构建并复算内存帧。头校验在下方完整回读时完成。
      timing.validated = timing.referenced;
    }
    long started = System.nanoTime();
    var bytes = computeBytes(encoded);
    var entry = WorkerPreparationCodec.read(bytes, Entry.class);
    if (!batch.equals(entry.batch()) || !ref.result().equals(entry.head())) {
      throw new IllegalArgumentException("JOURNAL_ENCODING_MISMATCH");
    }
    return new PartitionJournal.Prepared(ref, preparedWrite(bytes, started));
  }

  private Consumer<Runnable> preparedWrite(byte[] bytes, long started) {
    var records = List.of(new ProducerRecord<byte[], byte[]>(log.topic(), log.partition(), null, bytes));
    long elapsed = System.nanoTime() - started;
    return recheck -> transact(records, computation, 1, bytes.length, elapsed, recheck);
  }

  private static byte[] checkedBytes(Entry entry) {
    var bytes = encode(entry);
    if (!entry.equals(WorkerPreparationCodec.read(bytes, Entry.class)))
      throw new IllegalArgumentException("JOURNAL_ENCODING_MISMATCH");
    return bytes;
  }

  /** 同轮预留或结算共用一次事务，写入前核对可还原出相同的有序逐笔事件。 */
  @Override public void appendAll(List<Entry> entries, Runnable recheck) {
    long started = System.nanoTime();
    long size = 0;
    var records = new ArrayList<ProducerRecord<byte[], byte[]>>();
    if (encoding == DeliveryEncoding.BLOCK && entries.size() > 1) {
      var bytes = encode(DeliveryBlock.pack(entries));
      if (bytes[0] != '[' || !entries.equals(WorkerPreparationCodec.read(bytes, DeliveryBlock.class).expand()))
        throw new IllegalArgumentException("JOURNAL_BLOCK_ENCODING_MISMATCH");
      size = bytes.length;
      records.add(new ProducerRecord<>(log.topic(), log.partition(), null, bytes));
    } else {
      for (var entry : entries) {
        var bytes = checkedBytes(entry);
        size += bytes.length;
        records.add(new ProducerRecord<>(log.topic(), log.partition(), null, bytes));
      }
    }

    var timing = entries.get(0).delivery() == null ? computation : delivery;
    transact(records, timing, entries.size(), size, System.nanoTime() - started, recheck);
    if (timing == delivery) {
      // 连续轮先结算上一轮再预留下轮，合并事务只统计一次，不按事件数分摊。
      long elapsed = System.nanoTime() - started;
      if (entries.get(0).delivery().action() == DeliveryLedger.Action.RESERVE) delivery.reserveNanos += elapsed;
      else if (entries.get(entries.size() - 1).delivery().action() == DeliveryLedger.Action.RESERVE)
        delivery.combinedNanos += elapsed;
      else delivery.settleNanos += elapsed;
    }
  }

  private void transact(List<ProducerRecord<byte[], byte[]>> records, Timing timing, int count,
                        long size, long codecNanos, Runnable recheck) {
    long encoded = System.nanoTime();
    long checking, checked;
    producer.beginTransaction();
    try {
      var sends = records.stream().map(producer::send).toList();
      producer.flush();
      for (var send : sends) send.get(30, SECONDS);
      checking = System.nanoTime();
      recheck.run();
      checked = System.nanoTime();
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
    timing.transactions++;
    timing.records += count;
    timing.bytes += size;
    timing.codecNanos += codecNanos;
    timing.recheckNanos += checked - checking;
    timing.kafkaNanos += checking - encoded + (System.nanoTime() - checked);
  }

  @Override public void close() {
    if (producer != null) producer.close(Duration.ofSeconds(5));
  }
}
