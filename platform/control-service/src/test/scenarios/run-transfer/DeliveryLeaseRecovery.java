package io.gewu.platform.worker.commit;

import static io.gewu.platform.json.RuntimeIdentities.*;
import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Target;
import io.gewu.platform.control.application.DeliveryLeaseProbe;
import io.gewu.platform.control.domain.RunTransfer.Refused;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.delivery.*;
import java.nio.file.*;
import java.util.*;

/** 只由独占测试入口编译。换代时关闭原连接池及两本日志，目标与 Kafka 保留原件。 */
public final class DeliveryLeaseRecovery {
  private static final RuntimeJsonCodec JSON = new RuntimeJsonCodec();
  private static final byte[] BODY = "result".getBytes(UTF_8);
  private static final TargetDelivery.Limits LIMIT = new TargetDelivery.Limits(1, BODY.length);
  private final SchedulerKafka kafka;
  private final KafkaBatchLog.Binding computation;
  private final KafkaBatchLog.Binding receipts;
  private final DurableReceiptPeer peer;
  private final Path volume;
  // 仅供测试事后对账。恢复会话不使用此值构造请求或确认。
  private String originalReceipt;
  private int payloadReads;

  private DeliveryLeaseRecovery(SchedulerKafka kafka, DurableReceiptPeer peer) throws Exception {
    this.kafka = kafka;
    this.peer = peer;
    computation = kafka.newLog();
    receipts = kafka.newLog();
    volume = Files.createDirectory(Path.of("target/archive").toAbsolutePath());
    System.out.println("lease cluster=" + receipts.clusterId() + " compute=" + computation.topicId()
        + " delivery=" + receipts.topicId() + " peer=" + peer.port());
  }

  private TargetDelivery sender(DeliveryLeaseProbe control, RuntimeArchive archive,
                                RuntimeJournal compute, DeliveryJournal journal) {
    var binding = control.binding;
    var http = new DeliveryEndpoint.Http(peer.client());
    var access = new TargetDelivery.Access() {
      @Override public int size(Target target) { return archive.read(target.payloadDigest()).length; }

      @Override public byte[] read(Target target) {
        payloadReads++;
        return archive.read(target.payloadDigest());
      }

      @Override public void requireDelivery(Binding requested, DeliveryEndpoint route, TargetDelivery.Operation op) {
        // TargetDelivery 在同一次授权中先由 journal.requireWriter 回查租约，再校验实际路由。
        assertEquals(binding, requested);
        assertSame(http, route);
      }

      @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
        frame.requireAppend(compute.current());
        assertEquals(new TargetDelivery.Usage(1, BODY.length), additions);
      }
    };
    return new TargetDelivery(journal, access, LIMIT, Map.of(binding, new TargetDelivery.Route(http, LIMIT, LIMIT)));
  }

  private static RuntimeDelivery expected(RuntimeCommit frame) {
    var calculation = frame.calculations().get(0);
    var result = calculation.results().get(0);
    var target = result.targets().get(0);
    var head = JSON.reference(frame);
    var output = outputId(head.partition(), calculation.key(), result);
    var effect = effectId(output, target);
    return new RuntimeDelivery(2, head, output, target, effect, 1, attemptId(effect, 1), null);
  }

  private static void pending(DeliveryJournal journal, TargetDelivery worker, Binding binding,
                              RuntimeDelivery original, RuntimeCommit.Boundary start) {
    assertEquals(original.committed(), journal.scanned());
    assertEquals(start, journal.releaseThrough());
    assertEquals(new Position(original.committed(), 0), journal.progress(binding).firstOpen());
    assertEquals(List.of(new Attempt(original, null)), journal.item(original.effectId()).attempts());
    assertEquals(1, worker.status(binding).unknown());
    assertEquals(new TargetDelivery.Usage(1, BODY.length), worker.backlog());
    assertTrue(worker.poll(binding, SEND).isEmpty());
  }

  private Anchor rotate(DeliveryLeaseProbe control) throws Exception {
    var start = control.origin.head();
    var binding = control.binding;
    var archive = new RuntimeArchive(volume, 1_048_576);
    var original = expected(control.frame);
    // 与 WorkerTransferProbe 一致，预留阶段需要先从原件核实长度。
    archive.retain(original.target().payloadDigest(), BODY);
    try (var compute = control.access.open(kafka.settings(), computation, archive, start);
         var journal = open(kafka.settings(), receipts, start, 7, control.access.delivery(compute, control.bindings))) {
      var worker = sender(control, archive, compute, journal);
      assertEquals(original.committed(), worker.reserve(control.frame, compute.current()).original());
      var owner = compute.append(control.frame, "state".getBytes(UTF_8), target -> archive.read(target.payloadDigest()));
      control.verifyCommit(owner);
      assertEquals(RuntimeCommit.Decision.RESTORE_COMMITTED, worker.scan(owner.head()));
      var write = worker.poll(binding, SEND).orElseThrow();
      assertEquals(original, write.attempt());
      assertEquals(UNKNOWN, write.evidence().finding());
      pending(journal, worker, binding, original, start);
      var cut = journal.anchor();
      originalReceipt = verifyPeer(original, 204).receiptId();
      System.out.println("lease diskReceipt=" + originalReceipt + " attempt=" + original.attemptId().value());

      // 回执真实返回，旧确认已经发往 Kafka。控制库换租后，旧事务必须中止。
      peer.beforeProof = control::armRotation;
      try {
        assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class,
            () -> worker.poll(binding, LOOKUP)).getMessage());
      } finally {
        peer.beforeProof = () -> {};
      }
      control.verifyRotation(compute.current());
      assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
          journal::releaseThrough).getMessage());
      assertEquals("DELIVERY_REPLAY_REQUIRED", assertThrows(IllegalStateException.class,
          () -> worker.poll(binding, SEND)).getMessage());
      verifyPeer(original, 204, 200);
      System.out.println("lease old=7 current=8 owner=" + owner.ownerEpoch() + " DELIVERY_LEASE_DENIED"
          + " anchor=" + cut.sequence() + " release=" + cut.releaseThrough().commitSeq());
      return cut;
    }
  }

  private void recover(DeliveryLeaseProbe control, Anchor cut) throws Exception {
    var start = control.origin.head();
    var binding = control.binding;
    var archive = new RuntimeArchive(volume, 1_048_576);
    try (var compute = control.access.open(kafka.settings(), computation, archive, start)) {
      control.verifyCommit(compute.current());
      var frame = compute.committed(cut.scanned());
      assertEquals(control.frame, frame);
      var original = expected(frame);
      var access = control.access.delivery(compute, control.bindings);
      assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class, () -> access.requireWriter(7)).getMessage());
      var wrong = control.access.delivery(compute, PackageDigest.ofBytes("other".getBytes(UTF_8)));
      assertEquals("DELIVERY_LEASE_DENIED", assertThrows(Refused.class, () -> wrong.requireWriter(8)).getMessage());
      System.out.println("lease reopened partition=" + binding.partition().partitionId().value()
          + " frame=" + cut.scanned().frameDigest().value() + " binding=" + control.bindings.value()
          + " oldDenied=true wrongBindingDenied=true");

      try (var journal = open(kafka.settings(), receipts, start, 8, access, cut)) {
        var worker = sender(control, archive, compute, journal);
        pending(journal, worker, binding, original, start);
        assertEquals("QUERY_ORIGINAL_ATTEMPT", assertThrows(IllegalStateException.class,
            () -> journal.reserve(original.effectId(), BODY)).getMessage());
        var before = journal.anchor();
        peer.unavailable = true;
        var unknown = worker.poll(binding, LOOKUP).orElseThrow();
        assertEquals(original, unknown.attempt());
        assertEquals(UNKNOWN, unknown.evidence().finding());
        assertEquals(before, journal.anchor());
        pending(journal, worker, binding, original, start);
        verifyPeer(original, 204, 200, 503);

        peer.unavailable = false;
        var result = worker.poll(binding, LOOKUP).orElseThrow();
        assertEquals(original, result.attempt());
        assertEquals(CONFIRMED, result.evidence().finding());
        var saved = verifyPeer(original, 204, 200, 503, 200);
        assertEquals(saved.receiptId(), result.evidence().receipt().value());
        assertEquals(1, worker.status(binding).confirmed());
        assertEquals(new TargetDelivery.Usage(0, 0), worker.backlog());
        assertTrue(worker.poll(binding, SEND).isEmpty());
        assertTrue(worker.poll(binding, LOOKUP).isEmpty());
        assertEquals(1, payloadReads);
        assertEquals(original.committed(), journal.releaseThrough());
        System.out.println("lease new=8 target=" + binding.targetId().value() + " effect=" + saved.effectId()
            + " attempt=" + saved.attemptId() + " digest=" + saved.payloadDigest()
            + " unknownRelease=" + before.releaseThrough().commitSeq()
            + " release=" + journal.releaseThrough().commitSeq());
      }
      verifyLog(original);
    }
  }

  private DurableReceiptPeer.Applied verifyPeer(RuntimeDelivery original, Integer... statuses) throws Exception {
    var saved = peer.applied();
    assertEquals(original.target().targetId().value(), saved.targetId());
    assertEquals(original.effectId().value(), saved.effectId());
    assertEquals(original.attemptId().value(), saved.attemptId());
    assertEquals(original.target().payloadDigest().value(), saved.payloadDigest());
    assertTrue(Arrays.equals(BODY, Base64.getDecoder().decode(saved.body())));
    var calls = peer.requests();
    assertEquals(statuses.length, calls.size());
    for (int i = 0; i < statuses.length; i++)
      assertEquals(new DurableReceiptPeer.Request(i == 0 ? "PUT" : "GET", saved.targetId(), saved.effectId(),
          saved.attemptId(), saved.payloadDigest(), i == 0 ? BODY.length : 0, statuses[i]), calls.get(i));
    return saved;
  }

  private void verifyLog(RuntimeDelivery original) throws Exception {
    var trace = new ArrayList<String>();
    var raw = DeliveryJournalIT.read(kafka.settings(), receipts.log(), "read_uncommitted", trace);
    var committed = DeliveryJournalIT.read(kafka.settings(), receipts.log(), "read_committed", trace);
    trace.forEach(line -> System.out.println("lease " + line));
    assertEquals(List.of("7-GRANT", "7-SCAN", "7-SCAN", "7-RESERVE", "7-CONFIRM", "8-GRANT", "8-CONFIRM"),
        raw.stream().map(e -> e.epoch() + "-" + e.kind()).toList());
    assertEquals(JSON.write(original), raw.get(3).message());

    // 两代查到的回执都来自同一效果文件。只有旧代确认不能在已提交视图中出现。
    var saved = verifyPeer(original, 204, 200, 503, 200);
    assertEquals(originalReceipt, saved.receiptId());
    for (var event : List.of(raw.get(4), raw.get(6))) {
      var proof = JSON.read(event.message(), RuntimeDelivery.class);
      assertEquals(proof, original.reconcile(proof));
      assertEquals(saved.receiptId(), proof.confirmation().receiptId().value());
      System.out.println("lease proofEpoch=" + event.epoch() + " seq=" + event.sequence()
          + " attempt=" + proof.attemptId().value() + " receipt=" + proof.confirmation().receiptId().value());
    }
    raw.remove(4);
    assertEquals(raw, committed);
    for (int i = 0; i < committed.size(); i++) assertEquals(i + 1L, committed.get(i).sequence());
    for (var call : peer.requests())
      System.out.println("lease method=" + call.method() + " status=" + call.status() + " bytes=" + call.bytes());
  }

  public static void main(String[] args) throws Exception {
    var target = new ResultDelivery.Target(new Identity("http"), new Revision("1"));
    try (var kafka = new SchedulerKafka();
         var peer = new DurableReceiptPeer(Files.createDirectory(Path.of("target/peer")), target, true)) {
      kafka.start();
      var test = new DeliveryLeaseRecovery(kafka, peer);
      Anchor cut;
      try (var pool = DeliveryLeaseProbe.pool()) {
        cut = test.rotate(new DeliveryLeaseProbe(pool, true));
      }
      // 只将已核实的旧前缀引用交给新会话，原批与原尝试从持久记录重建。
      try (var pool = DeliveryLeaseProbe.pool()) {
        test.recover(new DeliveryLeaseProbe(pool, false), cut);
      }
    }
    System.out.println("lease verified");
  }
}
