package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

class KafkaRawBackupTest {
  private static final Source SOURCE = new Source(new Identity("plant-a"),
      new Identity("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ"));
  private static final TopicPartition TOPIC = new TopicPartition("inlet", 0);

  private static ConsumerRecords<byte[], byte[]> batch(long start, byte[]... payloads) {
    var records = new ArrayList<ConsumerRecord<byte[], byte[]>>();
    for (var bytes : payloads)
      records.add(new ConsumerRecord<>(TOPIC.topic(), 0, start++, null, bytes));
    return new ConsumerRecords<>(Map.of(TOPIC, records), Map.of(TOPIC, new OffsetAndMetadata(start)));
  }

  @Test void groupIsOwnedBySpaceAndPhysicalInstanceOnly() {
    var backup = new KafkaRawBackup(SOURCE, TOPIC.topic(), Map.of("group.id", "gewu-source-run"), v -> fail());
    var settings = backup.settings();
    assertEquals(KafkaRawBackup.groupId(SOURCE), settings.get("group.id"));
    assertNotEquals("gewu-source-run", settings.get("group.id"));
    assertNotEquals(settings.get("group.id"), KafkaRawBackup.groupId(
        new Source(new Identity("plant-b"), SOURCE.sourceInstanceId())));
    assertNotEquals(settings.get("group.id"), KafkaRawBackup.groupId(
        new Source(SOURCE.spaceId(), new Identity("kafka.plantA.BBBBBBBBBBBBBBBBBBBBBQ"))));
    assertEquals(false, settings.get("enable.auto.commit"));
    assertEquals("none", settings.get("auto.offset.reset"));
    assertEquals("read_committed", settings.get("isolation.level"));
    assertEquals(false, settings.get("allow.auto.create.topics"));
  }

  @Test void emptyPartitionAndPrefetchDoNotBecomeBackupReceipts() {
    var empty = new TopicPartition(TOPIC.topic(), 1);
    var records = new ConsumerRecords<>(Map.of(TOPIC, batch(100, new byte[0]).records(TOPIC)),
        Map.of(TOPIC, new OffsetAndMetadata(103), empty, new OffsetAndMetadata(0)));
    assertEquals(Map.of(TOPIC, new OffsetAndMetadata(101)), KafkaRawBackup.confirmedOffsets(records));
  }

  @Test void parseFailuresAndBinaryValuesSurviveWithoutRules() throws Exception {
    var root = Path.of("../contract-json/src/test/resources/source-catalog/v1/local");
    var codec = new SourceCatalogJsonCodec();
    var stream = new DataStreamJsonCodec().readStream(Files.readString(root.resolve("stream.json")));
    var broken = codec.readRecord(Files.readAllLines(root.resolve("records.jsonl")).get(3));
    assertThrows(WireException.class, () -> codec.parse(stream, broken));

    var saved = new HashMap<Offset, String>();
    var backup = new KafkaRawBackup(SOURCE, TOPIC.topic(), Map.of(), saved::putAll);
    backup.store(batch(102, broken.payload().getBytes(UTF_8), new byte[]{-1, 0}, new byte[0], null));
    assertArrayEquals(broken.payload().getBytes(UTF_8), Base64.getDecoder().decode(saved.get(broken.offset())));
    assertEquals("/wA=", saved.get(new Offset(SOURCE, 0, 103)));
    assertEquals("", saved.get(new Offset(SOURCE, 0, 104)));
    assertEquals("\\N", saved.get(new Offset(SOURCE, 0, 105)));
  }

  @Test void readBeforeRetryAndConflictNeverOverwriteStoredBytes() throws Exception {
    var requests = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        exchange.getRequestBody().readAllBytes();
        requests.incrementAndGet();
        var result = "0\t100\tYQ==\n".getBytes(UTF_8);
        exchange.sendResponseHeaders(200, result.length);
        exchange.getResponseBody().write(result);
      }
    });
    server.start();
    try {
      var archive = new ClickHouseArchive(SOURCE, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
          "test", "test", "test");
      var key = new Offset(SOURCE, 0, 100);
      archive.save(Map.of(key, "YQ=="));
      assertThrows(RawArchive.Conflict.class, () -> archive.save(Map.of(key, "Yg==")));
      var foreign = new Source(new Identity("plant-b"), SOURCE.sourceInstanceId());
      assertThrows(SecurityException.class, () -> archive.save(Map.of(new Offset(foreign, 0, 100), "YQ==")));
      assertEquals(2, requests.get());
    } finally {
      server.stop(0);
    }
  }

  @Test void successWithoutDurableReadbackCannotConfirmTheBatch() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        exchange.getRequestBody().readAllBytes();
        exchange.sendResponseHeaders(200, -1);
      }
    });
    server.start();
    try {
      var archive = new ClickHouseArchive(SOURCE, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
          "test", "test", "test");
      var error = assertThrows(IllegalStateException.class,
          () -> archive.save(Map.of(new Offset(SOURCE, 1, Long.MAX_VALUE), "")));
      assertEquals("RAW_WRITE_UNCONFIRMED", error.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test void truncatedRowCannotProveMatchingBytesOrAConflict() throws Exception {
    // 实际存的是 aaab。截掉最后一个 Base64 编码组后，剩下的前缀恰为 aaa 的合法编码。
    var row = "0\t100\tYWFhYg==\n";
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        exchange.getRequestBody().readAllBytes();
        var bytes = row.substring(0, row.length() - 5).getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    try {
      var archive = new ClickHouseArchive(SOURCE, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
          "test", "test", "test");
      for (var value : List.of("YWFh", "YWFhYg==")) {
        var failure = assertThrows(IllegalStateException.class,
            () -> archive.save(Map.of(new Offset(SOURCE, 0, 100), value)));
        assertEquals("INVALID_ARCHIVE_RESPONSE", failure.getMessage());
      }
    } finally {
      server.stop(0);
    }
  }

  @Test void partialWriteIsReconciledByPositionEvenWithGaps() throws Exception {
    var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        requests.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
        var response = switch (requests.size()) {
          case 1 -> "0\t109\tYQ==\n";
          case 2 -> "";
          default -> "0\t109\tYQ==\n0\t100\tYg==\n";
        };
        var bytes = response.getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    try {
      var archive = new ClickHouseArchive(SOURCE, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
          "test", "test", "test");
      archive.save(Map.of(new Offset(SOURCE, 0, 109), "YQ==", new Offset(SOURCE, 0, 100), "Yg=="));
      assertEquals(3, requests.size());
      assertTrue(requests.get(1).endsWith("\t0\t100\tYg==\n"));
      assertFalse(requests.get(1).contains("YQ=="));
    } finally {
      server.stop(0);
    }
  }
}
