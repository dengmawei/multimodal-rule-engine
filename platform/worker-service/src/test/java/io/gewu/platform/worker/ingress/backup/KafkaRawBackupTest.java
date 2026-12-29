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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntFunction;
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

  static String compact(String... rows) {
    return """
        {"meta":[{"name":"kafka_partition","type":"Int32"},
                 {"name":"kafka_offset","type":"Int64"},
                 {"name":"payload_base64","type":"Nullable(String)"}],
         "data":[
        """ + String.join(",\n", rows) + "\n],\"rows\":" + rows.length + "}\n";
  }

  /** 独占回环端点按请求顺序返回样本，保留请求以核对是否误补写。 */
  private static final class Endpoint implements AutoCloseable {
    final List<String> requests = new CopyOnWriteArrayList<>();
    final HttpServer server;
    final ClickHouseArchive archive;

    Endpoint(IntFunction<String> reply) throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", exchange -> {
        try (exchange) {
          requests.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
          var bytes = reply.apply(requests.size()).getBytes(UTF_8);
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
        }
      });
      server.start();
      archive = new ClickHouseArchive(SOURCE, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
          "test", "test", "test");
    }

    @Override public void close() { server.stop(0); }
  }

  @Test void readBeforeRetryAndConflictNeverOverwriteStoredBytes() throws Exception {
    try (var endpoint = new Endpoint(i -> compact("[0,\"100\",\"YQ==\"]"))) {
      var key = new Offset(SOURCE, 0, 100);
      endpoint.archive.save(Map.of(key, "YQ=="));
      assertThrows(RawArchive.Conflict.class, () -> endpoint.archive.save(Map.of(key, "Yg==")));
      var foreign = new Source(new Identity("plant-b"), SOURCE.sourceInstanceId());
      assertThrows(SecurityException.class, () -> endpoint.archive.save(Map.of(new Offset(foreign, 0, 100), "YQ==")));
      assertEquals(2, endpoint.requests.size());
    }
  }

  @Test void successWithoutDurableReadbackCannotConfirmTheBatch() throws Exception {
    try (var endpoint = new Endpoint(i -> i == 2 ? "" : compact())) {
      var error = assertThrows(IllegalStateException.class,
          () -> endpoint.archive.save(Map.of(new Offset(SOURCE, 1, Long.MAX_VALUE), "")));
      assertEquals("RAW_WRITE_UNCONFIRMED", error.getMessage());
      assertEquals(3, endpoint.requests.size());
    }
  }

  @Test void truncatedRowCannotProveMatchingBytesOrAConflict() throws Exception {
    var reply = compact("[0,\"100\",\"YWFhYg==\"]");
    try (var endpoint = new Endpoint(i -> reply.substring(0, reply.indexOf("Yg==")))) {
      for (var value : List.of("YWFh", "YWFhYg==")) {
        var failure = assertThrows(IllegalStateException.class,
            () -> endpoint.archive.save(Map.of(new Offset(SOURCE, 0, 100), value)));
        assertEquals("INVALID_ARCHIVE_RESPONSE", failure.getMessage());
      }
      assertEquals(2, endpoint.requests.size());
    }
  }

  @Test void partialWriteIsReconciledByPositionEvenWithGaps() throws Exception {
    try (var endpoint = new Endpoint(i -> switch (i) {
      case 1 -> compact("[0,\"109\",\"YQ==\"]");
      case 2 -> "";
      default -> compact("[0,\"109\",\"YQ==\"]", "[0,100,\"Yg==\"]");
    })) {
      endpoint.archive.save(Map.of(new Offset(SOURCE, 0, 109), "YQ==", new Offset(SOURCE, 0, 100), "Yg=="));
      assertEquals(3, endpoint.requests.size());
      assertTrue(endpoint.requests.get(0).endsWith("FORMAT JSONCompact"));
      assertTrue(endpoint.requests.get(1).contains("FORMAT TabSeparated\n"));
      assertTrue(endpoint.requests.get(1).endsWith("\t0\t100\tYg==\n"));
      assertFalse(endpoint.requests.get(1).contains("YQ=="));
      assertEquals(endpoint.requests.get(0), endpoint.requests.get(2));
    }
  }

  @Test void emptyBytesAndTombstonesRemainDistinctAtExactInt64Positions() throws Exception {
    var empty = new Offset(SOURCE, 0, 9007199254740993L);
    var tombstone = new Offset(SOURCE, 1, Long.MAX_VALUE);
    try (var endpoint = new Endpoint(i -> switch (i) {
      case 1 -> compact();
      case 2 -> "";
      default -> compact("[1,\"9223372036854775807\",null]", "[0,9007199254740993,\"\"]");
    })) {
      var values = Map.of(empty, "", tombstone, "\\N");
      endpoint.archive.save(values);
      endpoint.archive.save(values);
      assertThrows(RawArchive.Conflict.class, () -> endpoint.archive.save(Map.of(empty, "", tombstone, "")));
      assertThrows(RawArchive.Conflict.class, () -> endpoint.archive.save(Map.of(empty, "\\N", tombstone, "\\N")));
      assertEquals(6, endpoint.requests.size());
      var insert = endpoint.requests.get(1);
      assertTrue(insert.contains("\t0\t9007199254740993\t\n"));
      assertTrue(insert.contains("\t1\t9223372036854775807\t\\N\n"));
    }
    try (var endpoint = new Endpoint(i -> compact("[1,\"9223372036854775807\",\"\\\\N\"]"))) {
      assertThrows(RawArchive.Conflict.class, () -> endpoint.archive.save(Map.of(tombstone, "\\N")));
    }
  }

  @Test void invalidEnvelopeOrLossyNumbersNeverProveAbsenceOrConflict() throws Exception {
    var empty = compact();
    var replies = List.of("", " ", "{}", empty + "{}", empty + "error",
        empty.replace("\"rows\":0", "\"rows\":0,\"rows\":0"),
        empty.replace("\"rows\":0", "\"exception\":\"failed\",\"rows\":0"),
        empty.replace("\"rows\":0", "\"rows\":1"),
        empty.replace("\"rows\":0", "\"rows\":0.0"),
        empty.replace("kafka_offset", "other"), empty.replace("Int64", "Float64"),
        compact("[0,0,\"Yg==\"]").replace("\"rows\":1", "\"rows\":0"),
        compact("[0,0]"), compact("[0,0,1]"), compact("[0.0,0,\"\"]"),
        compact("[0,0.0,\"\"]"), compact("[0,9223372036854775808,\"\"]"),
        compact("[0,\"9223372036854775808\",\"\"]"), compact("[0,\"+0\",\"\"]"));
    try (var endpoint = new Endpoint(i -> replies.get(i - 1))) {
      for (int i = 0; i < replies.size(); i++) {
        var failure = assertThrows(IllegalStateException.class,
            () -> endpoint.archive.save(Map.of(new Offset(SOURCE, 0, 0), "")));
        assertEquals("INVALID_ARCHIVE_RESPONSE", failure.getMessage(), "case " + i);
        assertNull(failure.getCause());
        assertEquals(i + 1, endpoint.requests.size());
      }
    }
  }
}
