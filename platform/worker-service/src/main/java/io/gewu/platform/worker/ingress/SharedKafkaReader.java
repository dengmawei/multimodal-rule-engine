package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 单读线程持有一份授权域专用客户端。每组请求拉一条已提交记录，游标始终来自各运行的交接日志。 */
public final class SharedKafkaReader implements AutoCloseable {
  private final Key key;
  private final String topic;
  private final int maxBytes;
  private final FirstReceipt receipts;
  private final Admin admin;
  private final KafkaConsumer<byte[], byte[]> consumer;
  private Cursor active;
  private long fetched;

  /** Kafka 实际返回的记录数，包含重读和解析失败，不计空轮询及客户端内部预拉。 */
  public long fetched() { return fetched; }

  public SharedKafkaReader(Map<String, Object> settings, String topic, Key key, int maxBytes) {
    this(settings, topic, key, maxBytes, null);
  }

  /** 宿主按原始位置查证首次接收，异文或证据缺失必须拒绝。仅平台接入主题可明确采用 broker 追加时间。 */
  @FunctionalInterface
  public interface FirstReceipt {
    long require(Offset origin, PackageDigest digest, TimestampType type, long timestamp);

    static FirstReceipt platformAppendTime() {
      return (origin, digest, type, timestamp) -> {
        if (type != TimestampType.LOG_APPEND_TIME || timestamp < 0)
          throw new IllegalStateException("INGRESS_RECEIPT_UNPROVEN");
        return timestamp;
      };
    }
  }

  public SharedKafkaReader(Map<String, Object> settings, String topic, Key key, int maxBytes, FirstReceipt receipts) {
    this.key = Objects.requireNonNull(key);
    this.receipts = receipts;
    this.topic = Objects.requireNonNull(topic);
    if (maxBytes < 1) throw new IllegalArgumentException("INGRESS_LIMIT_INVALID");
    this.maxBytes = maxBytes;

    var config = new HashMap<>(settings);
    config.remove("group.id");
    config.remove("group.instance.id");
    config.put("enable.auto.commit", false);
    config.put("allow.auto.create.topics", false);
    config.put("auto.offset.reset", "none");
    config.put("isolation.level", "read_committed");
    config.put("max.poll.records", 1);

    admin = Admin.create(settings);
    try {
      requireOrigin();
      consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer());
    } catch (RuntimeException failure) {
      admin.close();
      throw failure;
    }
  }

  /** 在唤醒之后核实物理追加前沿。未决事务、已追加未接管或来源漂移均不能用空读掩盖。 */
  public boolean settled(Request request, long endExclusive) {
    var cursor = request.cursor();
    if (!key.equals(cursor.key()) || cursor.from() > endExclusive)
      throw new SecurityException("INGRESS_SCOPE_MISMATCH");
    request.check();
    requireOrigin();
    var partition = new TopicPartition(topic, cursor.partition());
    long stable = consumer.endOffsets(List.of(partition), Duration.ofSeconds(5)).get(partition);
    long high;
    try {
      request.check();
      high = admin.listOffsets(Map.of(partition, org.apache.kafka.clients.admin.OffsetSpec.latest()))
          .partitionResult(partition).get(5, java.util.concurrent.TimeUnit.SECONDS).offset();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("INGRESS_FRONTIER_INTERRUPTED", e);
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new IllegalStateException("INGRESS_FRONTIER_UNKNOWN", e);
    }
    requireOrigin();
    request.check();
    if (stable < cursor.from() || high < stable) throw new IllegalStateException("INGRESS_FRONTIER_CONFLICT");
    return Math.min(high, endExclusive) == cursor.from();
  }

  private void requireOrigin() {
    if (!key.stream().ref().sourceInstanceId().equals(KafkaPointReader.sourceIdentity(admin, topic)))
      throw new IllegalStateException("SOURCE_INSTANCE_CHANGED");
  }

  /** 每组只拉取和解析一次。禁止把不同起点、授权或代次的同一运行混入一次扇出。 */
  public List<Handoff> pollGroup(List<Request> group, Duration timeout) {
    var requests = List.copyOf(group);
    if (requests.isEmpty()) return List.of();
    var first = requests.get(0);
    var seen = new HashSet<Partition>();
    for (var request : requests) {
      if (!first.cursor().equals(request.cursor()) || !seen.add(request.ingress()))
        throw new IllegalArgumentException("INGRESS_GROUP_MISMATCH");
    }

    var result = poll(first, timeout);
    if (result.isEmpty()) return List.of();
    return requests.stream().map(request -> new Handoff(request, result.get())).toList();
  }

  /** 同组任选仍获授权的请求。空轮询可越过事务控制记录，但不产生业务确认。 */
  public Optional<Read> poll(Request request, Duration timeout) {
    return poll(request.cursor(), request::check, timeout);
  }

  /** v2 来源由已签发分区实时核权，旧入口仍执行原请求的会话校验。 */
  Optional<Read> poll(Cursor cursor, Runnable check, Duration timeout) {
    if (!key.equals(cursor.key())) throw new SecurityException("INGRESS_SCOPE_MISMATCH");
    check.run();

    var partition = new TopicPartition(topic, cursor.partition());
    try {
      if (!cursor.equals(active)) {
        consumer.assign(List.of(partition));
        consumer.seek(partition, cursor.from());
        active = cursor;
      }
      var records = consumer.poll(timeout);
      fetched = Math.addExact(fetched, records.count());
      requireOrigin();
      check.run();
      if (records.isEmpty()) return Optional.empty();

      // 交接完成前允许用原请求重读。读取成功或失败都不能沿用本地预拉位置跳过未确认项。
      var row = records.iterator().next();
      if (row.serializedValueSize() > maxBytes) throw new IllegalArgumentException("RECORD_TOO_LARGE");
      var raw = KafkaPointReader.decode(row.value());
      Long received = receipts == null ? null : receipts.require(
          new Offset(Source.of(key.stream().ref()), cursor.partition(), row.offset()),
          PackageDigest.ofBytes(row.value()), row.timestampType(), row.timestamp());
      var read = new Read(cursor, row.offset(), raw, received);
      active = new Cursor(key, cursor.partition(), read.offset() + 1);
      return Optional.of(read);
    } catch (RuntimeException failure) {
      active = null;
      throw failure;
    }
  }

  @Override public void close() {
    try {
      consumer.close();
    } finally {
      admin.close(Duration.ofSeconds(5));
    }
  }
}
