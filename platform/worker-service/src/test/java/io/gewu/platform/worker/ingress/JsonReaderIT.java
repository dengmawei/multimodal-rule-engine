package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 同一批真实报文在确认前只形成预览，确认后按资产库交付的快照读取。 */
class JsonReaderIT {
  private final Path root = Path.of(System.getenv("JSON_TRIAL"));
  private final String topic = System.getenv("JSON_TOPIC");
  private final Map<String, Object> config = Map.of("bootstrap.servers",
      "127.0.0.1:" + Integer.parseInt(System.getenv("POINT_KAFKA_PORT")), "max.poll.records", 1,
      "group.id", topic, "enable.auto.commit", true);

  @Test void compareWithPreviewAndCheckRestart() throws Exception {
    var codec = new DataStreamJsonCodec();
    for (int p = 0; p < 4; p++) {
      var group = new Identity("group" + p);
      var scope = new ReadScope(new Identity("plant-a"), Set.of(group));
      var ref = new SnapshotRef(scope.spaceId(), group, new Revision("1"),
          new PackageDigest(Files.readString(root.resolve(p + ".digest"))));
      var selection = new PointRouter.Selection(Files.readString(root.resolve(p + ".snapshot")), ref, 15000);
      var router = new PointRouter(List.of(selection), scope);
      var starts = Map.of(p, 0L);
      if ("rebuilt".equals(System.getenv("JSON_PHASE"))) {
        assertEquals("SOURCE_INSTANCE_CHANGED", assertThrows(IllegalStateException.class,
            () -> new KafkaPointReader(config, topic, starts, router)).getMessage());
        continue;
      }

      var preview = Files.readAllLines(root.resolve(p + ".preview")).stream().map(codec::readReading).toList();
      try (var reader = new KafkaPointReader(config, topic, starts, router)) {
        var first = next(reader, scope);
        assertEquals(preview.get(0), first.groups().get(0).reading().reading());
        assertEquals(preview, router.parse(p, 0, Files.readString(root.resolve(p + ".raw"))).readings());
        var unconfirmed = next(reader, scope);
        assertEquals(1, unconfirmed.source().position());
        assertTrue(unconfirmed.groups().isEmpty());
        var error = assertThrows(WireException.class, () -> next(reader, scope));
        assertEquals(List.of("", "", "/value", "/data/p_out").get(p),
            error.diagnostic().location().jsonPointer());
        assertEquals("READER_CLOSED", assertThrows(IllegalStateException.class,
            () -> reader.poll(scope, Duration.ZERO)).getMessage());
      }

      // 来源位置由宿主持有。重开不能绕过坏记录，同一会话重放已接管前缀也不能再次计算。
      try (var reader = new KafkaPointReader(config, topic, starts, router)) {
        assertTrue(next(reader, scope).duplicate());
        assertTrue(next(reader, scope).duplicate());
        assertThrows(WireException.class, () -> next(reader, scope));
      }
      System.out.printf("worker p=%d previewMatched=%d unconfirmed=0 replay=2 stoppedAt=2%n", p, preview.size());
    }
  }

  private static PointRouter.Step next(KafkaPointReader reader, ReadScope scope) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      var batch = reader.poll(scope, Duration.ofMillis(500));
      if (!batch.steps().isEmpty()) return batch.steps().get(0);
    }
    throw new AssertionError("Kafka 未在限时内返回预期读数");
  }
}
