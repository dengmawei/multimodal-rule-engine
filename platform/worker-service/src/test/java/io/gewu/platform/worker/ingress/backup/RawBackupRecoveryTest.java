package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static io.gewu.platform.worker.ingress.backup.KafkaRawBackupTest.compact;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.plan.BackupObservation.Query;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.InMemoryJournal;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.*;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.WakeupException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 归档替身只追加文件，不自行去重。每次重开更换 HTTP 端点和消费者，只保留文件与模拟组提交。 */
class RawBackupRecoveryTest {
  private static Identity id(String value) { return new Identity(value); }
  private static final Uuid INSTANCE = new Uuid(0, 1);
  private static final Source SOURCE = new Source(id("plant"), id("kafka.lab." + INSTANCE));
  private static final TopicPartition INPUT = new TopicPartition("pump", 0);
  private static final String RAW = "{\"deviceId\":\"D1\",\"timestamp\":100,\"properties\":{\"de\":25}}";
  private static final List<String> VALUES = List.of(RAW, RAW, RAW.replace("D1", "D9"), "{}");
  private static final String PREFIX = SOURCE.spaceId().value() + "\t" + SOURCE.sourceInstanceId().value() + "\t";
  private static final Query QUERY = new Query("worker", SOURCE.spaceId().value(), SOURCE.sourceInstanceId().value());

  @TempDir Path root;
  private Map<TopicPartition, OffsetAndMetadata> group = Map.of();

  @Test void pausedReadbackAndUnknownCommitResumeFromTheGroupWithoutReinserting() throws IOException {
    var log = new InMemoryJournal();
    var run = computation(log, 1);
    consume(0, 1, Fault.NONE);
    assertGroup(1);
    assertLedger(1);

    // 位置 1 已写入，回读末行不完整。本地 poll 到 2，组提交必须停在 1。
    consume(1, 2, Fault.TRUNCATED_READ);
    assertGroup(1);
    assertLedger(2);
    assertEquals(0L, run.next().get(0));

    // 备份暂停期间，计算入口独立接管两条同文原报和一条过滤记录，重开后保留自己的位置。
    for (int i = 0; i < 3; i++) SharedSample.commitAndReplay(run, 0, i, VALUES.get(i));
    var recovered = computation(log, 2);
    assertEquals(3L, recovered.next().get(0));
    assertGroup(1);
    assertLedger(2);

    // 重开先核对位置 1，再补 2 和 3。模拟提交结果未知且未落位，下一会话必须再次从 1 读。
    consume(1, 4, Fault.COMMIT_TIMEOUT);
    assertGroup(1);
    assertLedger(4);
    consume(1, 4, Fault.NONE);
    assertGroup(4);
    assertLedger(4);
    assertEquals(3L, recovered.next().get(0));
  }

  @Test void lostReplyAfterGroupCommitDoesNotRollBackTheReopenedSession() throws IOException {
    // 调用方未收到确认，下一次组分配却已能查到提交。相同原文在新位置仍须独立记账。
    consume(0, 1, Fault.COMMIT_REPLY_LOST);
    assertGroup(1);
    assertLedger(1);
    consume(1, 2, Fault.NONE);
    assertGroup(2);
    assertLedger(2);
  }

  @Test void emptyHttpResponseDoesNotAuthorizeAnInsert() throws IOException {
    consume(0, 1, Fault.COMMIT_TIMEOUT);
    assertIncompleteRead(1, Fault.EMPTY_READ);
  }

  @Test void cutAfterAWholeRowCannotReinsertTheMissingTail() throws IOException {
    consume(0, 2, Fault.COMMIT_TIMEOUT);
    assertIncompleteRead(2, Fault.ROW_CUT);
  }

  @Test void cutAfterAMatchingRowCannotHideAConflict() throws IOException {
    consume(0, 1, Fault.COMMIT_TIMEOUT);
    Files.writeString(root.resolve("rows.tsv"), PREFIX + "0\t0\tYQ==\n", StandardOpenOption.APPEND);
    assertIncompleteRead(1, Fault.ROW_CUT);
    consume(0, 1, Fault.CONFLICT);
    assertTrue(group.isEmpty());
  }

  @Test void cutAfterWriteCannotCommitEvenWhenAllRequestedRowsAreVisible() throws IOException {
    consume(0, 1, Fault.CUT_AFTER_WRITE);
    assertTrue(group.isEmpty());
    assertLedger(1);
    consume(0, 1, Fault.NONE);
    assertGroup(1);
    assertLedger(1);
  }

  private void assertIncompleteRead(int end, Fault fault) throws IOException {
    var file = root.resolve("rows.tsv");
    var before = Files.readAllLines(file);
    consume(0, end, fault);
    assertEquals(before, Files.readAllLines(file));
    assertTrue(group.isEmpty());
  }

  private enum Fault {
    NONE, TRUNCATED_READ, COMMIT_TIMEOUT, COMMIT_REPLY_LOST, EMPTY_READ, ROW_CUT, CUT_AFTER_WRITE, CONFLICT
  }

  private void consume(int start, int end, Fault fault) throws IOException {
    var admin = mock(Admin.class, RETURNS_DEEP_STUBS);
    when(admin.describeCluster().clusterId()).thenReturn(KafkaFuture.completedFuture("lab"));
    var topic = new TopicDescription(INPUT.topic(), false, List.of(), Set.of(), INSTANCE);
    when(admin.describeTopics(List.of(INPUT.topic())).allTopicNames())
        .thenReturn(KafkaFuture.completedFuture(Map.of(INPUT.topic(), topic)));

    var server = archive(fault);
    try (var consumer = new MockConsumer<byte[], byte[]>("none") {
      @Override public void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout) {
        assertEquals(Map.of(INPUT, new OffsetAndMetadata(end)), offsets);
        if (fault == Fault.COMMIT_TIMEOUT) throw new TimeoutException("COMMIT_UNKNOWN");
        super.commitSync(offsets, timeout);
        if (fault == Fault.COMMIT_REPLY_LOST) throw new TimeoutException("COMMIT_UNKNOWN");
      }
    }) {
      var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
      var backup = new KafkaRawBackup(SOURCE, INPUT.topic(), Map.of(), origin, "test", "test", "test");
      assertEquals(KafkaRawBackup.groupId(SOURCE), backup.settings().get("group.id"));
      consumer.schedulePollTask(() -> {
        consumer.commitSync(group);
        consumer.rebalance(List.of(INPUT));
        assertEquals(start, consumer.position(INPUT));
        for (int i = start; i < end; i++)
          consumer.addRecord(new ConsumerRecord<>(INPUT.topic(), 0, i, null, VALUES.get(i).getBytes(UTF_8)));
      });
      // 仅在成功处理本批后用下一次 poll 结束夹具，不依赖后台线程和重试等待。
      consumer.schedulePollTask(consumer::wakeup);
      switch (fault) {
        case NONE -> assertThrows(WakeupException.class, () -> backup.consume(admin, consumer));
        case CONFLICT -> assertThrows(RawArchive.Conflict.class, () -> backup.consume(admin, consumer));
        case TRUNCATED_READ, EMPTY_READ, ROW_CUT, CUT_AFTER_WRITE -> assertEquals("INVALID_ARCHIVE_RESPONSE",
            assertThrows(IllegalStateException.class, () -> backup.consume(admin, consumer)).getMessage());
        case COMMIT_TIMEOUT, COMMIT_REPLY_LOST -> assertEquals("COMMIT_UNKNOWN",
            assertThrows(TimeoutException.class, () -> backup.consume(admin, consumer)).getMessage());
      }
      group = consumer.committed(Set.of(INPUT));
      assertEquals(end, consumer.position(INPUT));
      assertEquals(fault == Fault.NONE, backup.observe(QUERY).committedAt() != null);
    } finally {
      server.stop(0);
    }
  }

  private HttpServer archive(Fault fault) throws IOException {
    var file = root.resolve("rows.tsv");
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var reads = new AtomicInteger();
    server.createContext("/", exchange -> {
      try (exchange) {
        var query = exchange.getRequestURI().getQuery();
        var body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        if (!query.contains("&param_positions=")) {
          var rows = body.lines().filter(line -> line.startsWith(PREFIX)).toList();
          Files.write(file, rows, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
          exchange.sendResponseHeaders(200, -1);
          return;
        }

        var rows = new ArrayList<String>();
        if (Files.exists(file)) {
          for (var row : Files.readAllLines(file)) {
            var fields = row.split("\t", -1);
            if (query.contains("(" + fields[2] + "," + fields[3] + ")")) {
              var payload = fields[4].equals("\\N") ? "null" : "\"" + fields[4] + "\"";
              rows.add("[" + fields[2] + ",\"" + fields[3] + "\"," + payload + "]");
            }
          }
        }
        var response = compact(rows.toArray(String[]::new));
        int read = reads.incrementAndGet();
        if (read == 1 && fault == Fault.EMPTY_READ) response = "";
        if (read == 1 && fault == Fault.ROW_CUT || read == 2 && fault == Fault.CUT_AFTER_WRITE) {
          var first = rows.get(0);
          response = response.substring(0, response.indexOf(first) + first.length());
        } else if (read == 2 && fault == Fault.TRUNCATED_READ) {
          response = response.substring(0, response.indexOf(rows.get(0)) + rows.get(0).length() - 4);
        }
        var bytes = response.getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    return server;
  }

  private void assertGroup(long next) {
    assertEquals(Map.of(INPUT, new OffsetAndMetadata(next)), group);
  }

  private void assertLedger(int count) throws IOException {
    var rows = Files.readAllLines(root.resolve("rows.tsv"));
    assertEquals(count, rows.size());
    for (int i = 0; i < count; i++) {
      var encoded = Base64.getEncoder().encodeToString(VALUES.get(i).getBytes(UTF_8));
      assertEquals(PREFIX + "0\t" + i + "\t" + encoded, rows.get(i));
    }
  }

  private static IngressRun computation(InMemoryJournal log, int epoch) {
    var ref = new StreamRef(SOURCE.spaceId(), SOURCE.sourceInstanceId(),
        id("pump"), new Revision("1"), new Revision("1"));
    var stream = new DataStreamContract(1, ref, List.of(
        new PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "C")));
    var key = new Key(stream, PackageDigest.ofBytes("read".getBytes(UTF_8)), id("live"));
    var source = new Partition(SOURCE.spaceId(), id("run"), id("v1"), id("source"), id("in"));
    var plan = new Subscription(key, source, Map.of(0, 0L), id("compute"), Map.of(id("D1"), List.of(id("g1"))));
    var permit = new Permit(source, epoch, id("permit-" + epoch));
    return new IngressRun(plan, (space, run, version, stage, subject) -> subject, (s, p) -> {},
        permit, log.open(plan.start(), plan.version(), permit));
  }
}
