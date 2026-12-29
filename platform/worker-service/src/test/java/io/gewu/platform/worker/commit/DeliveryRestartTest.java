package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.RESTORE_COMMITTED;
import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.delivery.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 子 JVM 运行正式交付逻辑。两个回环目标由父 JVM 独立保管，退出后只按落盘前缀恢复。 */
class DeliveryRestartTest extends TargetFixture {
  private final RecoverySamples source = new RecoverySamples();
  private long lease = 1;

  DeliveryRestartTest() throws IOException {}

  @Override public void requireWriter(long epoch) {
    if (epoch != lease) throw new SecurityException("DELIVERY_LEASE_DENIED");
  }

  /** 仅模拟串行已提交事件和提交回调，不模拟 Kafka 的事务隔离或磁盘掉电。 */
  private final class Prefix implements Log {
    private final Path path;

    Prefix(Path root) { path = root.resolve("delivery.jsonl"); }

    @Override public void fenceAndReplay(Consumer<Event> reader) {
      if (Files.notExists(path)) return;
      try {
        for (var line : Files.readAllLines(path))
          reader.accept(KafkaBatchLog.canonical(line.getBytes(UTF_8), Event.class));
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }

    @Override public void append(Event event, Runnable recheck) {
      // 第二代已拿到真回执，提交前被撤权。第三代提交成功后丢失日志响应。
      boolean confirm = event.kind() == Kind.CONFIRM;
      if (confirm && event.epoch() == 2) lease = 3;
      recheck.run();

      try {
        Files.writeString(path, WorkerPreparationCodec.write(event) + "\n", CREATE, APPEND);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
      if (confirm && event.epoch() == 3) throw new IllegalStateException("CONFIRM_REPLY_LOST");
    }

    @Override public void close() {}
  }

  private TargetDelivery session(DeliveryJournal journal, HttpTarget first, HttpTarget second) {
    return new TargetDelivery(journal, this, many, Map.of(
        left, new TargetDelivery.Route(new DeliveryEndpoint.Http(first), one, many),
        right, new TargetDelivery.Route(new DeliveryEndpoint.Http(second), one, many)));
  }

  private HttpTarget client(Binding binding, DataInputStream pipe) throws IOException {
    return new HttpTarget(target(binding), "http://127.0.0.1:" + pipe.readInt(), pipe.readUTF(),
        Duration.ofSeconds(3), HttpTarget.Capability.LOOKUP, 1);
  }

  public static void main(String[] args) throws Exception {
    var worker = new DeliveryRestartTest();
    worker.deliver(Path.of(args[0]), new DataInputStream(System.in));
    Runtime.getRuntime().halt(74);
  }

  private void deliver(Path root, DataInputStream pipe) throws IOException {
    var journal = new DeliveryJournal(start, lease, this, new Prefix(root));
    var worker = session(journal, client(left, pipe), client(right, pipe));
    assertEquals(RESTORE_COMMITTED, worker.scan(reserve(worker, original)));
    assertEquals(CONFIRMED, worker.poll(left, SEND).orElseThrow().evidence().finding());
    assertEquals(UNKNOWN, worker.poll(right, SEND).orElseThrow().evidence().finding());
    assertPending(journal, worker);

    // 在 B 未决时保存 42 号基点。其后计算继续推进，不能借零输出批跳过未决项。
    var base = RuntimeCheckpoint.capture(source.cut, frame, source.baseState, journal);
    Files.writeString(root.resolve("proof.json"), WorkerPreparationCodec.write(base.retain(root)));
    for (var ref : List.of(codec.reference(source.input), source.head)) {
      frames.put(ref, source.frames.get(ref));
      assertEquals(RESTORE_COMMITTED, worker.scan(reserve(worker, ref)));
    }
    assertEquals(start, journal.releaseThrough());
  }

  private void exitAfterDelivery(Path root, ReceiptPeer first, ReceiptPeer second) throws Exception {
    String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var args = Files.writeString(root.resolve("worker.args"), "-cp \"" + cp.replace('\\', '/') + "\"");
    var java = Path.of(System.getProperty("java.home"), "bin", "java");
    var child = new ProcessBuilder(java.toString(), "@" + args, getClass().getName(), root.toString())
        .redirectErrorStream(true).redirectOutput(root.resolve("child.log").toFile()).start();
    try {
      try (var pipe = new DataOutputStream(child.getOutputStream())) {
        first.connectChild(pipe);
        second.connectChild(pipe);
      }
      assertTrue(child.waitFor(60, SECONDS), "交付子进程未退出");
      assertEquals(74, child.exitValue(), "子进程未到达未决交付断点");
    } finally {
      if (child.isAlive()) assertTrue(child.destroyForcibly().waitFor(10, SECONDS));
    }
  }

  private void assertPending(DeliveryJournal journal, TargetDelivery worker) {
    assertEquals(List.of(new Attempt(b, null)), journal.item(b.effectId()).attempts());
    assertEquals(new Position(original, 1), journal.progress(right).firstOpen());
    assertEquals(start, journal.releaseThrough());
    assertEquals(journal.scanned(), journal.progress(left).releaseThrough());
    assertEquals(1, worker.status(right).unknown());
    assertEquals(new TargetDelivery.Usage(1, bytes), worker.backlog());
    assertTrue(worker.poll(left, SEND).isEmpty());
    assertTrue(worker.poll(right, SEND).isEmpty());
  }

  private void verifyTarget(ReceiptPeer peer, RuntimeDelivery expected, DeliveryJournal journal,
                            String... methods) {
    var effect = expected.effectId().value();
    assertEquals(List.of(methods), peer.requests.stream().map(ReceiptPeer.Request::method).toList());
    for (var request : peer.requests) {
      assertEquals(effect, request.effectId());
      assertEquals(expected.attemptId().value(), request.attemptId());
      assertEquals(expected.target().payloadDigest().value(), request.payloadDigest());
      assertEquals("PUT".equals(request.method()) ? new String(payload, UTF_8) : "", request.payload());
    }
    assertEquals(Set.of(effect), peer.effects.keySet());
    var applied = peer.effects.get(effect);
    assertEquals(expected.attemptId().value(), applied.attemptId());
    assertEquals(new String(payload, UTF_8), applied.payload());
    assertEquals(expected.target().payloadDigest().value(), applied.proof().payloadDigest());
    var item = journal.item(expected.effectId());
    assertEquals(1, item.attempts().size());
    var confirmed = item.attempts().get(0).delivery();
    assertEquals(original, confirmed.committed());
    assertEquals(expected.attemptId(), confirmed.attemptId());
    assertEquals(applied.proof().receiptId(), confirmed.confirmation().receiptId().value());
  }

  @Test void restartQueriesOnlyTheOriginalAndFencesLateConfirmation(@TempDir Path root) throws Exception {
    try (var first = new ReceiptPeer(target(left)); var second = new ReceiptPeer(target(right))) {
      second.fault = ReceiptPeer.Fault.LOST;
      exitAfterDelivery(root, first, second);
      assertEquals(Set.of(b.effectId().value()), second.effects.keySet());

      var proof = WorkerPreparationCodec.read(Files.readAllBytes(root.resolve("proof.json")),
          RuntimeCheckpoint.Proof.class);
      var base = RuntimeCheckpoint.load(root, proof);
      assertEquals(original, base.at());
      frames.putAll(source.frames);
      var log = new Prefix(root);
      var aClient = first.client(HttpTarget.Capability.LOOKUP, 1, 3000);
      var bClient = second.client(HttpTarget.Capability.LOOKUP, 1, 3000);
      lease = 2;
      try (var journal = new DeliveryJournal(start, 2, this, log, base.delivery())) {
        var cut = RuntimeRecovery.recover(base, journal, source, reader -> {
          reader.accept(source.input);
          reader.accept(source.timer);
        }).checkpoint();
        assertEquals(source.head, cut.at());
        assertEquals(source.head, cut.delivery().scanned());
        assertEquals(source.live.nextPositions(), cut.nextPositions());
        assertEquals(source.timer.pendingActions(), cut.pendingActions());
        assertArrayEquals(source.timerState, cut.stateBytes());

        var worker = session(journal, aClient, bClient);
        var before = journal.anchor();
        second.fault = ReceiptPeer.Fault.ABSENT;
        assertEquals(UNKNOWN, worker.poll(right, LOOKUP).orElseThrow().evidence().finding());
        assertEquals(before, journal.anchor());
        assertPending(journal, worker);

        second.fault = ReceiptPeer.Fault.NONE;
        assertEquals("DELIVERY_LEASE_DENIED", assertThrows(SecurityException.class,
            () -> worker.poll(right, LOOKUP)).getMessage());
        assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
            () -> worker.poll(right, SEND)).getMessage());
      }

      try (var journal = new DeliveryJournal(start, 3, this, log, base.delivery())) {
        var worker = session(journal, aClient, bClient);
        assertPending(journal, worker);
        assertEquals("CONFIRM_REPLY_LOST", assertThrows(IllegalStateException.class,
            () -> worker.poll(right, LOOKUP)).getMessage());
        assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
            journal::releaseThrough).getMessage());
      }

      lease = 4;
      try (var journal = new DeliveryJournal(start, 4, this, log, base.delivery())) {
        var worker = session(journal, aClient, bClient);
        assertEquals(source.head, journal.releaseThrough());
        assertEquals(new TargetDelivery.Usage(0, 0), worker.backlog());
        for (var binding : List.of(left, right)) {
          assertEquals(1, journal.progress(binding).confirmed());
          assertTrue(worker.poll(binding, SEND).isEmpty());
          assertTrue(worker.poll(binding, LOOKUP).isEmpty());
        }
        verifyTarget(first, a, journal, "PUT");
        verifyTarget(second, b, journal, "PUT", "GET", "GET", "GET");
        assertEquals(List.of(ReceiptPeer.Fault.LOST, ReceiptPeer.Fault.ABSENT,
            ReceiptPeer.Fault.NONE, ReceiptPeer.Fault.NONE),
            second.requests.stream().map(ReceiptPeer.Request::fault).toList());

        var persisted = new ArrayList<Event>();
        log.fenceAndReplay(persisted::add);
        assertEquals(List.of(1L, 3L), persisted.stream().filter(event -> event.kind() == Kind.CONFIRM)
            .map(Event::epoch).toList());
      }
    }
  }
}
