package io.gewu.platform.verification;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** 只为真实联验拥有隔离 Topic。平台全程经 broker 读取，夹具不调用接管或执行写接口。 */
final class KafkaRunFixture implements AutoCloseable {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final String endpoint;
  private final String topic = "gewu-run-" + UUID.randomUUID();
  private final int partitions;
  private final Admin admin;
  private final KafkaProducer<byte[], byte[]> producer;
  private KafkaConsumer<byte[], byte[]> reader;
  private long publishedBytes;

  record Input(int partition, String kind, Object watermark, String payload) {}
  record Position(String clusterId, String topicId, long start, long end, long checkpoint) {}
  record BrokerRecovery(Position before, Position after, JsonNode volume) {}
  record PacedBatch(Map<Integer, Long> offsets, long submitMillis, long acknowledgeMillis) {}
  record RawPosition(String clusterId, String topic, String topicId, int partition, long offset,
                     long acknowledgedAtMillis) {}

  KafkaRunFixture(String endpoint, int partitions) throws Exception {
    assertTrue(endpoint.matches("127\\.0\\.0\\.1:[1-9][0-9]{0,4}"));
    assertTrue(partitions >= 1 && partitions <= 2, "本机容量夹具支持一条或两条独立来源分区");
    this.endpoint = endpoint;
    this.partitions = partitions;
    this.admin = Admin.create(Map.of("bootstrap.servers", endpoint));
    try {
      admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1))).all().get(15, TimeUnit.SECONDS);
      this.producer = new KafkaProducer<>(Map.of("bootstrap.servers", endpoint),
          new ByteArraySerializer(), new ByteArraySerializer());
    } catch (Exception failure) {
      admin.close(Duration.ZERO);
      throw failure;
    }
  }

  /** 原始报文不套事件信封。每次调用都生产新记录，即使内容与时间戳完全相同。 */
  RawPosition sendRaw(int partition, byte[] payload) throws Exception {
    if (partition < 0 || partition >= partitions) throw new IllegalArgumentException("无效分区");
    var cluster = admin.describeCluster().clusterId().get(15, TimeUnit.SECONDS);
    var instance = topicId();
    var result = producer.send(new ProducerRecord<>(topic, partition, null, payload))
        .get(15, TimeUnit.SECONDS);
    long acknowledged = System.currentTimeMillis();
    assertEquals(partition, result.partition());
    assertTrue(result.hasOffset());
    assertEquals(instance, topicId(), "生产期间主题实例已更换");
    publishedBytes += payload.length;
    return new RawPosition(cluster, topic, instance, partition, result.offset(), acknowledged);
  }

  private String topicId() throws Exception {
    var id = admin.describeTopics(List.of(topic)).allTopicNames()
        .get(15, TimeUnit.SECONDS).get(topic).topicId();
    assertNotEquals(Uuid.ZERO_UUID, id, "broker 必须支持主题实例标识");
    return id.toString();
  }

  /** 旁路查证只读原位置，不加入平台消费组，不改提交位点。 */
  byte[] reread(RawPosition position) throws Exception {
    assertEquals(topic, position.topic());
    assertEquals(position.clusterId(), admin.describeCluster().clusterId().get(15, TimeUnit.SECONDS));
    assertEquals(position.topicId(), topicId());
    var source = new TopicPartition(topic, position.partition());
    if (reader == null) {
      reader = new KafkaConsumer<>(Map.of("bootstrap.servers", endpoint,
          "enable.auto.commit", false, "auto.offset.reset", "none"),
          new ByteArrayDeserializer(), new ByteArrayDeserializer());
    }
    reader.assign(List.of(source));
    reader.seek(source, position.offset());
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    do {
      for (var record : reader.poll(Duration.ofMillis(500))) {
        assertEquals(position.offset(), record.offset());
        assertEquals(position.topicId(), topicId());
        return record.value();
      }
    } while (System.nanoTime() < deadline);
    throw new IllegalStateException("无法重读原位置 " + position);
  }

  void configure(Properties control, Path privateFile, String bearer, String space, String runRequest,
      String runSpec, long start, long end, int retainedPositions) throws Exception {
    var credentials = new Properties();
    credentials.setProperty("source.bearer", "Bearer " + bearer);
    PreviewApplicationsIT.save(privateFile, credentials);
    String prefix = "gewu.kafka-source.";
    control.setProperty(prefix + "enabled", "true");
    control.setProperty(prefix + "bootstrap-servers", endpoint);
    control.setProperty(prefix + "credentials-file", privateFile.toString());
    control.setProperty(prefix + "topic", topic);
    control.setProperty(prefix + "space-id", space);
    control.setProperty(prefix + "run-request-id", runRequest);
    control.setProperty(prefix + "run-spec-fingerprint", runSpec);
    for (int partition = 0; partition < partitions; partition++) {
      control.setProperty(prefix + "initial-offsets[" + partition + "]", "0");
    }
    if (retainedPositions > 0) {
      control.setProperty(prefix + "continuous", "true");
      control.setProperty(prefix + "segment-size", Integer.toString(PeriodKafkaSustainedVerifier.SEGMENT));
      control.setProperty(prefix + "retained-positions", Integer.toString(retainedPositions));
    } else {
      control.setProperty(prefix + "analysis-start-millis", Long.toString(start));
      control.setProperty(prefix + "analysis-end-millis", Long.toString(end));
      control.setProperty(prefix + "finish-on-end", "true");
    }
  }

  long send(String kind, Object watermark, String payload) throws Exception {
    assertEquals(1, partitions, "故障与恢复夹具使用单个分区");
    return producer.send(record(new Input(0, kind, watermark, payload))).get(15, TimeUnit.SECONDS).offset();
  }

  Map<Integer, Long> sendBatch(List<Input> batch) throws Exception {
    var pending = batch.stream().map(input -> producer.send(record(input))).toList();
    return acknowledgedOffsets(batch, pending);
  }

  PacedBatch sendAtRate(List<Input> batch, int recordsPerSecond) throws Exception {
    return sendAtRate(batch, recordsPerSecond, new SendProgress());
  }

  /** 提交数和已核对的连续回执前缀分开保留。中断时，未核对的请求仍可能在 broker 生效。 */
  static final class SendProgress {
    long started, submitted, acknowledged;
    int sent, verified;
    int minDataBytes = Integer.MAX_VALUE, maxDataBytes, tailBytes;
  }

  PacedBatch sendAtRate(List<Input> batch, int recordsPerSecond, SendProgress progress) throws Exception {
    // 预先编码固定输入并以小批调度发送，提交计时及 broker 回执计时分开。
    var records = batch.stream().map(this::record).toList();
    var pending = new ArrayList<Future<RecordMetadata>>(records.size());
    assertEquals(partitions, producer.partitionsFor(topic).size());
    for (int index = 0; index < records.size(); index++) {
      int length = records.get(index).value().length;
      if (batch.get(index).kind().equals("DATA")) {
        progress.minDataBytes = Math.min(progress.minDataBytes, length);
        progress.maxDataBytes = Math.max(progress.maxDataBytes, length);
      } else progress.tailBytes = length;
    }
    long started = progress.started = System.nanoTime();
    for (int index = 0; index < records.size(); index++) {
      if (index % 50 == 0) {
        long due = started + TimeUnit.SECONDS.toNanos(index) / recordsPerSecond;
        long remaining;
        while ((remaining = due - System.nanoTime()) > 0) {
          if (Thread.interrupted()) throw new InterruptedException("本机发送试验中断");
          LockSupport.parkNanos(remaining);
        }
      }
      pending.add(producer.send(records.get(index)));
      progress.sent++;
    }
    long submitted = progress.submitted = System.nanoTime();
    var offsets = acknowledgedOffsets(batch, pending, progress);
    progress.acknowledged = System.nanoTime();
    return new PacedBatch(offsets, TimeUnit.NANOSECONDS.toMillis(submitted - started),
        TimeUnit.NANOSECONDS.toMillis(progress.acknowledged - started));
  }

  private static Map<Integer, Long> acknowledgedOffsets(List<Input> batch, List<Future<RecordMetadata>> pending)
      throws Exception {
    return acknowledgedOffsets(batch, pending, new SendProgress());
  }

  private static Map<Integer, Long> acknowledgedOffsets(List<Input> batch, List<Future<RecordMetadata>> pending,
      SendProgress progress) throws Exception {
    var nextOffsets = new LinkedHashMap<Integer, Long>();
    for (int index = 0; index < pending.size(); index++) {
      var result = pending.get(index).get(15, TimeUnit.SECONDS);
      int partition = batch.get(index).partition();
      assertEquals(partition, result.partition());
      assertEquals(nextOffsets.getOrDefault(partition, 0L).longValue(), result.offset());
      nextOffsets.put(partition, result.offset() + 1);
      progress.verified++;
    }
    return Map.copyOf(nextOffsets);
  }

  long publishedBytes() {
    return publishedBytes;
  }

  private ProducerRecord<byte[], byte[]> record(Input source) {
    var input = new LinkedHashMap<String, Object>();
    input.put("kind", source.kind());
    input.put("watermark", source.watermark());
    input.put("eventPayload", source.payload());
    var value = JSON.writeValueAsString(input).getBytes(StandardCharsets.UTF_8);
    publishedBytes += value.length;
    return new ProducerRecord<>(topic, source.partition(), null, value);
  }

  long brokerOffset(String runId) throws Exception {
    assertEquals(1, partitions, "单分区位点不可用于聚合结果");
    return brokerOffsets(runId).get(0);
  }

  void simulateLostTailAcknowledgement(String runId, long nextOffset) throws Exception {
    assertEquals(1, partitions);
    String group = "gewu-source-" + UUID.fromString(runId);
    assertEquals(nextOffset + 1, brokerOffset(runId));
    awaitGroupInactive(runId);
    // 仅改本夹具创建的原生组位点，模拟完成时尾部确认丢失，入箱和帧材料保持真实。
    admin.alterConsumerGroupOffsets(group, Map.of(new TopicPartition(topic, 0),
        new org.apache.kafka.clients.consumer.OffsetAndMetadata(nextOffset))).all().get(10, TimeUnit.SECONDS);
    assertEquals(nextOffset, brokerOffset(runId));
  }

  void awaitGroupInactive(String runId) throws Exception {
    String group = "gewu-source-" + UUID.fromString(runId);
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    do {
      var description = admin.describeConsumerGroups(List.of(group)).all().get(5, TimeUnit.SECONDS).get(group);
      if (description.members().isEmpty()) return;
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    fail("测试消费组仍有活跃成员");
  }

  Map<Integer, Long> brokerOffsets(String runId) throws Exception {
    var offsets = admin.listConsumerGroupOffsets("gewu-source-" + runId).partitionsToOffsetAndMetadata()
        .get(15, TimeUnit.SECONDS);
    var observed = new LinkedHashMap<Integer, Long>();
    for (int partition = 0; partition < partitions; partition++) {
      var offset = offsets.get(new TopicPartition(topic, partition));
      observed.put(partition, offset == null ? -1L : offset.offset());
    }
    return Map.copyOf(observed);
  }

  boolean archivesOnHandoff() {
    return System.getProperty("wp17.kafka-broker-fixture") != null;
  }

  Position position(String runId) throws Exception {
    var partition = new TopicPartition(topic, 0);
    var clusterId = admin.describeCluster().clusterId().get(15, TimeUnit.SECONDS);
    var topicId = admin.describeTopics(List.of(topic)).allTopicNames().get(15, TimeUnit.SECONDS).get(topic).topicId();
    var start = admin.listOffsets(Map.of(partition, OffsetSpec.earliest())).partitionResult(partition)
        .get(15, TimeUnit.SECONDS).offset();
    var end = admin.listOffsets(Map.of(partition, OffsetSpec.latest())).partitionResult(partition)
        .get(15, TimeUnit.SECONDS).offset();
    return new Position(clusterId, topicId.toString(), start, end, brokerOffset(runId));
  }

  BrokerRecovery restoreBrokerArchive(String runId, Position before, Path evidence) throws Exception {
    var fixture = Path.of(System.getProperty("wp17.kafka-broker-fixture")).toRealPath();
    var ownership = JSON.readTree(Files.readString(fixture.resolve("fixture.json")));
    assertEquals(endpoint, ownership.required("bootstrap").asText());
    assertEquals(before.clusterId(), ownership.required("clusterId").asText());
    var script = SourcePolicy.root().resolve("build-support/wp17-kafka-local-recovery.ps1");
    var log = evidence.resolve("broker-restore.log");
    var process = new ProcessBuilder(System.getProperty("wp17.restore-pwsh"), "-NoProfile", "-File", script.toString(),
        "-Action", "Restore", "-FixtureRoot", fixture.toString(), "-KafkaHome", System.getProperty("wp17.kafka-home"))
        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
    assertTrue(process.waitFor(75, TimeUnit.SECONDS), "Kafka 归档恢复未结束");
    assertEquals(0, process.exitValue(), () -> "Kafka 归档恢复失败，见 " + log);
    var volumeFile = fixture.resolve("recovery.json");
    var volume = JSON.readTree(Files.readString(volumeFile));
    Files.copy(volumeFile, evidence.resolve("broker-restore-volume.json"));
    assertNotEquals(volume.required("oldProcess").asLong(), volume.required("newProcess").asLong());
    assertTrue(volume.required("matchedFiles").asInt() > 0);
    var after = position(runId);
    assertEquals(before, after, "接续前须核对原集群、主题身份、保留范围和已提交 offset");
    return new BrokerRecovery(before, after, volume);
  }

  @Override
  public void close() throws Exception {
    try (admin) {
      if (reader != null) reader.close();
      producer.close();
      if (Boolean.getBoolean("kafka.fixture.delete-topics")) {
        admin.deleteTopics(List.of(topic)).all().get(15, TimeUnit.SECONDS);
      }
    }
  }
}
