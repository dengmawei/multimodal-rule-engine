package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 单读线程持有一份授权域专用客户端。每组请求拉一条已提交记录，游标始终来自各运行的交接日志。 */
public final class SharedKafkaReader implements AutoCloseable {
  private final Key key;
  private final String topic;
  private final int maxBytes;
  private final Admin admin;
  private final KafkaConsumer<byte[], byte[]> consumer;
  private Cursor active;
  private long fetched;

  /** Kafka 实际返回的记录数，包含重读和解析失败，不计空轮询及客户端内部预拉。 */
  public long fetched() { return fetched; }

  public SharedKafkaReader(Map<String, Object> settings, String topic, Key key, int maxBytes) {
    this.key = Objects.requireNonNull(key);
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
    var cursor = request.cursor();
    if (!key.equals(cursor.key())) throw new SecurityException("INGRESS_SCOPE_MISMATCH");
    request.check();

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
      request.check();
      if (records.isEmpty()) return Optional.empty();

      // 交接完成前允许用原请求重读。读取成功或失败都不能沿用本地预拉位置跳过未确认项。
      var row = records.iterator().next();
      if (row.serializedValueSize() > maxBytes) throw new IllegalArgumentException("RECORD_TOO_LARGE");
      var read = new Read(cursor, row.offset(), KafkaPointReader.decode(row.value()));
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
