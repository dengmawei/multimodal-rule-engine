package integration;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

/** 隔离演练的数据通道。分区 0 只由控制日志写入，1、2 分别收件，3 回传尚无写权的计算候选。 */
public final class PressureChannel implements AutoCloseable {
  public static final int RESULTS = 3;
  public record Work(IdentityProof target, Permit permit, Boundary head, String previous, double inlet) {}
  public record Reply(IdentityProof sender, PartitionUpdate.Candidate candidate) {}

  private final String topic;
  private final KafkaConsumer<byte[], byte[]> reader;
  private final KafkaProducer<byte[], byte[]> writer;

  public PressureChannel(String broker, String topic, int inbox) {
    this.topic = topic;
    reader = new KafkaConsumer<>(Map.of("bootstrap.servers", broker, "max.poll.records", 1,
        "isolation.level", "read_committed", "enable.auto.commit", false, "auto.offset.reset", "none"),
        new ByteArrayDeserializer(), new ByteArrayDeserializer());
    var partition = new TopicPartition(topic, inbox);
    reader.assign(List.of(partition));
    reader.seek(partition, 0);
    writer = new KafkaProducer<>(Map.of("bootstrap.servers", broker, "acks", "all"),
        new ByteArraySerializer(), new ByteArraySerializer());
  }

  public <T> T receive(Class<T> type) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
    while (System.nanoTime() < deadline) {
      for (var record : reader.poll(Duration.ofMillis(200)))
        return WorkerPreparationCodec.read(record.value(), type);
    }
    throw new IllegalStateException("PRESSURE_RECEIVE_TIMEOUT");
  }

  public void send(int destination, Object body) throws Exception {
    var bytes = WorkerPreparationCodec.write(body).getBytes(UTF_8);
    writer.send(new ProducerRecord<>(topic, destination, null, bytes)).get(30, TimeUnit.SECONDS);
  }

  @Override public void close() {
    try (var owned = reader) { writer.close(); }
  }
}
