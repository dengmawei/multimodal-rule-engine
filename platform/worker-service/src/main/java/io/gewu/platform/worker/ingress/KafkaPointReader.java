package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.contracts.DataStreamContract.RecordPosition;
import io.gewu.platform.contracts.Identity;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 宿主在同一消费线程持续调用 poll，独占手动分配的客户端。保留计算会话，不提交消费组位点。 */
public final class KafkaPointReader implements AutoCloseable {
  /** 拉取批次与可安全计算的前缀分开对账。ends 为本轮各分区不包含在内的末端位置。 */
  public record Batch(Map<Integer, Long> ends, List<RecordPosition> fetched, List<PointRouter.Step> steps) {
    public Batch {
      ends = Map.copyOf(ends);
      fetched = List.copyOf(fetched);
      steps = List.copyOf(steps);
    }
  }

  private final Admin admin;
  private final KafkaConsumer<byte[], byte[]> consumer;
  private final String topic;
  private final List<TopicPartition> partitions;
  private final PointRouter session;
  private PointMerge merge;
  private boolean closed;

  public KafkaPointReader(Map<String, Object> settings, String topic, Map<Integer, Long> starts,
      PointRouter session) {
    starts = Map.copyOf(starts);
    if (starts.isEmpty() || starts.entrySet().stream().anyMatch(e -> e.getKey() < 0 || e.getValue() < 0))
      throw new IllegalArgumentException("INVALID_SOURCE_POSITION");
    this.session = Objects.requireNonNull(session);
    this.topic = Objects.requireNonNull(topic);
    partitions = starts.keySet().stream().sorted().map(p -> new TopicPartition(topic, p)).toList();

    var config = new HashMap<>(settings);
    config.remove(ConsumerConfig.GROUP_ID_CONFIG);
    config.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
    config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
    config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none");
    config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);

    admin = Admin.create(settings);
    try {
      requireOrigin();
      consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer());
      try {
        consumer.assign(partitions);
        for (var partition : partitions) consumer.seek(partition, starts.get(partition.partition()));
      } catch (RuntimeException ex) {
        consumer.close();
        throw ex;
      }
    } catch (RuntimeException ex) {
      admin.close();
      throw ex;
    }
  }

  /** 与接入登记使用相同的物理身份。同名主题重建后必须重新冻结快照。 */
  public static Identity sourceIdentity(Admin admin, String topic) {
    try {
      var cluster = admin.describeCluster().clusterId().get(10, TimeUnit.SECONDS);
      var metadata = admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS);
      var topicId = metadata.get(topic).topicId();
      if (cluster == null || !cluster.matches("[a-zA-Z0-9_-]{1,90}") || topicId == null || Uuid.ZERO_UUID.equals(topicId))
        throw new IllegalStateException("SOURCE_IDENTITY_UNAVAILABLE");
      return new Identity("kafka." + cluster + "." + topicId);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("SOURCE_LOOKUP_INTERRUPTED", ex);
    } catch (ExecutionException | TimeoutException ex) {
      throw new IllegalStateException("SOURCE_LOOKUP_FAILED", ex);
    }
  }

  private void requireOrigin() {
    if (!session.source().sourceInstanceId().equals(sourceIdentity(admin, topic)))
      throw new IllegalStateException("SOURCE_INSTANCE_CHANGED");
  }

  /** 不以空批结束运行。宿主负责决定停读、刷新权限和接收结果，退出后由持有者关闭客户端。 */
  public void run(Supplier<ReadScope> authorization, Duration timeout, BooleanSupplier running,
      java.util.function.Consumer<Batch> receiver) {
    while (running.getAsBoolean()) receiver.accept(poll(authorization.get(), timeout));
  }

  public Batch poll(ReadScope scope, Duration timeout) {
    if (closed) throw new IllegalStateException("READER_CLOSED");
    session.requireAccess(scope);

    try {
      var batch = fetch(timeout, Integer.MAX_VALUE, Integer.MAX_VALUE);
      return new Batch(batch.ends(), batch.fetched(), session.route(scope, batch.ready()));
    } catch (RuntimeException failure) {
      // 拉取游标可能已前移，失败后必须从可核对的位置重新打开，不能跳过本批。
      try { close(); }
      catch (RuntimeException release) { failure.addSuppressed(release); }
      throw failure;
    }
  }

  record Prefix(Map<Integer, Long> ends, List<RecordPosition> fetched, List<PointRouter.Message> ready) {}

  /** 恢复未完成的归并轮次，防止停机期间追加的队首插入已冻结前缀。 */
  void resumeRound(Map<Integer, Long> starts, Map<Integer, Long> ends) {
    if (ends.isEmpty()) return;
    merge = new PointMerge(ends);
    starts.forEach((id, start) -> {
      if (start >= ends.get(id)) merge.append(id, List.of(), start);
    });
    pauseBuffered();
  }

  int buffered() { return merge == null ? 0 : merge.buffered(); }

  boolean needsHead() {
    return merge != null && partitions.stream().anyMatch(p -> merge.needsInput(p.partition()));
  }

  private void pauseBuffered() {
    consumer.resume(partitions);
    if (merge != null)
      consumer.pause(partitions.stream().filter(p -> !merge.needsInput(p.partition())).toList());
  }

  /** 只在有下游容量时调用。保留队首时可直接交给下一阶段，不再预拉新批次。 */
  Prefix fetch(Duration timeout, int limit, int maxBytes) {
    var fetched = new ArrayList<RecordPosition>();
    if (merge == null || needsHead()) {
      var records = consumer.poll(timeout);
      // 重建后新分区可能一直为空。空批也要查证来源，旧游标不能等待新主题追到同一位置。
      if (merge == null && records.isEmpty()) {
        requireOrigin();
        return new Prefix(Map.of(), List.of(), List.of());
      }

      // 以首个非空批次之后的各分区可见末端划定本轮。静默分区无需虚构读数或等待超时。
      if (merge == null) {
        var ends = new HashMap<Integer, Long>();
        consumer.endOffsets(partitions).forEach((p, end) -> ends.put(p.partition(), end));
        merge = new PointMerge(ends);
      }
      for (var partition : partitions) {
        int id = partition.partition();
        if (!merge.needsInput(id)) continue;
        long end = merge.ends().get(id);
        var rows = new ArrayList<PointRouter.Message>();
        for (var record : records.records(partition)) {
          if (record.offset() >= end) break;
          if (record.serializedValueSize() > maxBytes) throw new IllegalArgumentException("RECORD_TOO_LARGE");
          var row = session.parse(id, record.offset(), decode(record.value()));
          rows.add(row);
          fetched.add(row.source());
        }
        long position = consumer.position(partition);
        // 本轮进行中追加的数据交给下一轮，不能随本次 poll 丢弃。
        if (position > end) consumer.seek(partition, end);
        merge.append(id, rows, position);
      }
    }
    requireOrigin();
    var ready = merge.drain(limit);
    var ends = merge.ends();
    if (merge.finished()) merge = null;
    pauseBuffered();
    return new Prefix(ends, fetched, ready);
  }

  boolean roundFinished() { return merge == null; }

  private static String decode(byte[] payload) {
    if (payload == null) throw new IllegalArgumentException("EMPTY_RECORD");
    try {
      return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
    } catch (CharacterCodingException ex) {
      throw new IllegalArgumentException("INVALID_UTF8", ex);
    }
  }

  @Override public void close() {
    if (closed) return;
    closed = true;
    merge = null;
    try {
      consumer.close(CloseOptions.timeout(Duration.ofSeconds(5)));
    } finally {
      admin.close(Duration.ofSeconds(5));
    }
  }
}
