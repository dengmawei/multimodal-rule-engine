package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.RESTORE_COMMITTED;
import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.delivery.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 真实 Kafka 交付日志与独立落盘的双 HTTP 目标。计算原件和控制授权仍由本用例提供。 */
public class DeliveryKafkaRestartIT extends TargetFixture {
  private final RuntimeCommit.Boundary tail = add(original);
  private long lease = 1;
  private volatile boolean returningProof;
  private int checks;

  DeliveryKafkaRestartIT() throws IOException {}

  @Override public void requireWriter(long epoch) {
    // 仅收到 B 的有效 GET 后启动撤权。两次检查分别位于追加前、Kafka 发送成功后提交前。
    if (epoch == 2 && returningProof && ++checks == 2) lease = 3;
    if (epoch != lease) throw new SecurityException("DELIVERY_LEASE_DENIED");
  }

  private TargetDelivery session(DeliveryJournal journal, HttpTarget first, HttpTarget second) {
    return new TargetDelivery(journal, this, many, Map.of(
        left, new TargetDelivery.Route(new DeliveryEndpoint.Http(first), one, many),
        right, new TargetDelivery.Route(new DeliveryEndpoint.Http(second), one, many)));
  }

  private HttpTarget client(Binding binding, DataInputStream pipe) throws IOException {
    return new HttpTarget(target(binding), "http://127.0.0.1:" + pipe.readInt(), pipe.readUTF(),
        Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
  }

  public static void main(String[] args) throws Exception {
    assertEquals(1, args.length);
    try (var pipe = new DataInputStream(System.in)) {
      assertEquals(ProcessHandle.current().parent().orElseThrow().pid(), pipe.readLong());
      var broker = pipe.readUTF();
      assertTrue(broker.matches("127\\.0\\.0\\.1:[0-9]+"));
      var log = new KafkaBatchLog.Binding(pipe.readUTF(), Uuid.fromString(pipe.readUTF()),
          new TopicPartition(pipe.readUTF(), 0));
      var fixture = new DeliveryKafkaRestartIT();
      var journal = open(Map.of("bootstrap.servers", broker), log, fixture.start, 1, fixture);
      fixture.send(journal, pipe);
      // 此处不关闭日志或交付会话。交接文件只记录已验证的前缀引用，不包含尝试或回执。
      Files.writeString(Path.of(args[0]), WorkerPreparationCodec.write(journal.anchor()),
          StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
      Runtime.getRuntime().halt(77);
    }
  }

  private void send(DeliveryJournal journal, DataInputStream pipe) throws IOException {
    var worker = session(journal, client(left, pipe), client(right, pipe));
    assertEquals(RESTORE_COMMITTED, worker.scan(reserve(worker, original)));
    assertEquals(CONFIRMED, worker.poll(left, SEND).orElseThrow().evidence().finding());
    var unanswered = worker.poll(right, SEND).orElseThrow();
    assertEquals(b, unanswered.attempt());
    assertEquals(UNKNOWN, unanswered.evidence().finding());
    assertEquals(2, reads);

    // 后续零输出批可以继续扫描，但不能越过 B 归还前批原件。
    assertEquals(RESTORE_COMMITTED, worker.scan(reserve(worker, tail)));
    assertPending(journal, worker);
  }

  private Anchor interrupt(Path root, SchedulerKafka kafka, KafkaBatchLog.Binding log,
                           DurableReceiptPeer first, DurableReceiptPeer second) throws Exception {
    var anchor = root.resolve("anchor.json");
    var cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var args = Files.writeString(root.resolve("worker.args"), "-cp \"" + cp.replace('\\', '/') + "\"");
    var child = new ProcessBuilder(JournalBroker.javaPath(), "-Xmx192m", "@" + args,
        getClass().getName(), anchor.toString()).redirectErrorStream(true)
        .redirectOutput(root.resolve("child.log").toFile()).start();
    try {
      try (var pipe = new DataOutputStream(child.getOutputStream())) {
        pipe.writeLong(ProcessHandle.current().pid());
        pipe.writeUTF((String) kafka.settings().get("bootstrap.servers"));
        pipe.writeUTF(log.clusterId());
        pipe.writeUTF(log.topicId().toString());
        pipe.writeUTF(log.log().topic());
        first.connect(pipe);
        second.connect(pipe);
      }
      assertTrue(child.waitFor(60, SECONDS), "交付子进程未退出");
      assertEquals(77, child.exitValue(), "未到达 B 未决断点");
    } finally {
      if (child.isAlive()) assertTrue(child.destroyForcibly().waitFor(10, SECONDS));
    }

    var cut = WorkerPreparationCodec.read(Files.readAllBytes(anchor), Anchor.class);
    assertEquals(tail, cut.scanned());
    assertEquals(start, cut.releaseThrough());
    System.out.println("delivery child=" + child.pid() + " exit=" + child.exitValue()
        + " anchor=" + cut.sequence() + " digest=" + cut.digest().value()
        + " scanned=" + cut.scanned().commitSeq() + " release=" + cut.releaseThrough().commitSeq());
    return cut;
  }

  private void assertPending(DeliveryJournal journal, TargetDelivery worker) {
    assertEquals(tail, journal.scanned());
    assertEquals(List.of(new Attempt(b, null)), journal.item(b.effectId()).attempts());
    assertEquals(new Position(original, 1), journal.progress(right).firstOpen());
    assertEquals(start, journal.releaseThrough());
    assertEquals(tail, journal.progress(left).releaseThrough());
    assertEquals(1, worker.status(right).unknown());
    assertEquals(new TargetDelivery.Usage(1, bytes), worker.backlog());
    assertTrue(worker.poll(left, SEND).isEmpty());
    assertTrue(worker.poll(right, SEND).isEmpty());
  }

  private DurableReceiptPeer.Applied verifyPeer(DurableReceiptPeer peer, RuntimeDelivery expected,
                                                Integer... statuses) throws IOException {
    var applied = peer.applied();
    assertEquals(expected.target().targetId().value(), applied.targetId());
    assertEquals(expected.effectId().value(), applied.effectId());
    assertEquals(expected.attemptId().value(), applied.attemptId());
    assertEquals(expected.target().payloadDigest().value(), applied.payloadDigest());
    assertTrue(Arrays.equals(payload, Base64.getDecoder().decode(applied.body())));
    var calls = peer.requests();
    assertEquals(List.of(statuses), calls.stream().map(DurableReceiptPeer.Request::status).toList());
    for (int i = 0; i < calls.size(); i++) {
      assertEquals(new DurableReceiptPeer.Request(i == 0 ? "PUT" : "GET", applied.targetId(),
          applied.effectId(), applied.attemptId(), applied.payloadDigest(), i == 0 ? bytes : 0,
          statuses[i]), calls.get(i));
    }
    return applied;
  }

  private static RuntimeDelivery originalAttempt(RuntimeDelivery value) {
    return new RuntimeDelivery(value.formatVersion(), value.committed(), value.outputId(), value.target(),
        value.effectId(), value.attemptNo(), value.attemptId(), null);
  }

  private void assertReceipt(RuntimeDelivery expected, RuntimeDelivery actual, DurableReceiptPeer.Applied saved) {
    assertEquals(originalAttempt(expected), originalAttempt(actual));
    assertEquals(saved.receiptId(), actual.confirmation().receiptId().value());
  }

  private void verifyLog(SchedulerKafka kafka, KafkaBatchLog.Binding log, DurableReceiptPeer.Applied savedA,
                         DurableReceiptPeer.Applied savedB) {
    var trace = new ArrayList<String>();
    var raw = DeliveryJournalIT.read(kafka.settings(), log.log(), "read_uncommitted", trace);
    var committed = DeliveryJournalIT.read(kafka.settings(), log.log(), "read_committed", trace);
    trace.forEach(line -> System.out.println("delivery " + line));

    // 失权的旧确认确已送达。仅此一条不在已提交前缀中，且其回执与下一代查到的原件一致。
    var rejected = raw.stream().filter(e -> e.epoch() == 2 && e.kind() == Kind.CONFIRM).toList();
    assertEquals(1, rejected.size());
    assertReceipt(b, codec.read(rejected.get(0).message(), RuntimeDelivery.class), savedB);
    raw.remove(rejected.get(0));
    assertEquals(committed, raw);
    for (int i = 0; i < committed.size(); i++) assertEquals(i + 1L, committed.get(i).sequence());
    assertEquals(List.of("1-GRANT", "1-SCAN", "1-SCAN", "1-RESERVE", "1-CONFIRM", "1-RESERVE",
            "1-SCAN", "1-SCAN", "2-GRANT", "3-GRANT", "3-CONFIRM", "4-GRANT"),
        committed.stream().map(e -> e.epoch() + "-" + e.kind()).toList());
    assertEquals(List.of(originalAttempt(a), b), committed.stream().filter(e -> e.kind() == Kind.RESERVE)
        .map(e -> codec.read(e.message(), RuntimeDelivery.class)).toList());
    var confirmations = committed.stream().filter(e -> e.kind() == Kind.CONFIRM).toList();
    assertReceipt(a, codec.read(confirmations.get(0).message(), RuntimeDelivery.class), savedA);
    assertReceipt(b, codec.read(confirmations.get(1).message(), RuntimeDelivery.class), savedB);
  }

  @Test void restartQueriesDiskEffectAndRejectsStaleKafkaConfirmation(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka();
         var first = new DurableReceiptPeer(Files.createDirectory(root.resolve("A")), target(left), false);
         var second = new DurableReceiptPeer(Files.createDirectory(root.resolve("B")), target(right), true)) {
      System.out.println("delivery peerPorts=" + first.port() + "," + second.port());
      kafka.start();
      var log = kafka.newLog();
      System.out.println("delivery cluster=" + log.clusterId() + " topicId=" + log.topicId()
          + " partition=" + log.log());
      var cut = interrupt(root, kafka, log, first, second);
      var savedA = verifyPeer(first, a, 200);
      var savedB = verifyPeer(second, b, 204);

      lease = 2;
      try (var journal = open(kafka.settings(), log, start, lease, this, cut)) {
        var worker = session(journal, first.client(), second.client());
        assertPending(journal, worker);
        var before = journal.anchor();
        second.unavailable = true;
        var unknown = worker.poll(right, LOOKUP).orElseThrow();
        assertEquals(b, unknown.attempt());
        assertEquals(UNKNOWN, unknown.evidence().finding());
        assertEquals("QUERY_ORIGINAL_ATTEMPT", assertThrows(IllegalStateException.class,
            () -> journal.reserve(b.effectId(), payload)).getMessage());
        assertEquals(before, journal.anchor());
        assertPending(journal, worker);
        verifyPeer(second, b, 204, 503);

        second.unavailable = false;
        second.beforeProof = () -> returningProof = true;
        assertEquals("DELIVERY_LEASE_DENIED", assertThrows(SecurityException.class,
            () -> worker.poll(right, LOOKUP)).getMessage());
        assertEquals(2, checks);
        assertEquals(3, lease);
        assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
            journal::releaseThrough).getMessage());
        assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
            () -> worker.poll(right, SEND)).getMessage());
        verifyPeer(second, b, 204, 503, 200);
        System.out.println("delivery epoch=2 unknownRelease=" + before.releaseThrough().commitSeq()
            + " checks=" + checks + " DELIVERY_LEASE_DENIED DELIVERY_REPLAY_REQUIRED");
      }

      second.beforeProof = () -> {};
      try (var journal = open(kafka.settings(), log, start, lease, this, cut)) {
        var worker = session(journal, first.client(), second.client());
        assertPending(journal, worker);
        var result = worker.poll(right, LOOKUP).orElseThrow();
        assertEquals(b, result.attempt());
        assertEquals(CONFIRMED, result.evidence().finding());
        assertEquals(savedB.receiptId(), result.evidence().receipt().value());
        assertEquals(tail, journal.releaseThrough());
        System.out.println("delivery epoch=3 release=" + journal.releaseThrough().commitSeq());
      }

      lease = 4;
      try (var journal = open(kafka.settings(), log, start, lease, this, cut)) {
        var worker = session(journal, first.client(), second.client());
        assertEquals(tail, journal.releaseThrough());
        assertEquals(new TargetDelivery.Usage(0, 0), worker.backlog());
        for (var expected : List.of(a, b)) {
          var binding = binding(expected);
          var saved = binding.equals(left) ? savedA : savedB;
          var progress = journal.progress(binding);
          assertEquals(tail, progress.releaseThrough());
          assertEquals(1, progress.confirmed());
          assertTrue(worker.poll(binding, SEND).isEmpty());
          assertTrue(worker.poll(binding, LOOKUP).isEmpty());
          var attempts = journal.item(expected.effectId()).attempts();
          assertEquals(1, attempts.size());
          assertReceipt(expected, attempts.get(0).delivery(), saved);
          System.out.println("delivery target=" + saved.targetId() + " effect=" + saved.effectId()
              + " attempt=" + saved.attemptId() + " digest=" + saved.payloadDigest()
              + " receipt=" + saved.receiptId() + " release=" + progress.releaseThrough().commitSeq());
        }
      }
      assertEquals(0, reads);
      assertTrue(savedA.equals(verifyPeer(first, a, 200)));
      assertTrue(savedB.equals(verifyPeer(second, b, 204, 503, 200, 200)));
      for (var peer : List.of(first, second)) {
        for (var request : peer.requests())
          System.out.println("delivery target=" + request.targetId() + " " + request.method()
              + " status=" + request.status() + " bytes=" + request.bytes());
      }
      verifyLog(kafka, log, savedA, savedB);
    }
  }
}
