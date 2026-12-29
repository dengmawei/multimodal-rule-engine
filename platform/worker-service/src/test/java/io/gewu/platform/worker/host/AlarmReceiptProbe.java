package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.*;
import java.nio.file.*;
import java.util.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 测试者持有的另一条日志只消费已确认的告警原件。没有正式旁路时不能把此处的追加
 * 说成原图同批责任，也不能用它申请原图租约。交付预留、查证、结算和目标落盘均走真实实现。
 */
final class AlarmReceiptProbe implements AutoCloseable, DeliveryJournal.Access, TargetDelivery.Access {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private final EventPartition source;
  private final RuntimeArchive archive;
  private final AlarmTestLog copy;
  private final PowerHttpIT.Peer peer;
  private final DeliveryEndpoint.Http endpoint;
  private final DeliveryJournal.Binding binding;
  private final KafkaBatchLog.Binding log;
  private final Map<String, Object> settings;
  private final PackageDigest scope;
  private DeliveryJournal receipts;
  private TargetDelivery queue;
  private long epoch;
  private RuntimeDelivery trigger;
  private boolean revoked;

  AlarmReceiptProbe(SchedulerKafka kafka, Path root, EventPartition source, AlarmChannel.Reserve request)
      throws Exception {
    this.source = source;
    assertEquals(id("sustained-alarm"), source.part.stageId());
    assertEquals(id("p0"), source.part.partitionId());
    settings = kafka.settings();
    log = kafka.newLog();
    archive = new RuntimeArchive(Files.createDirectory(root.resolve("copy")), WorkerPreparationCodec.MAX_BYTES);
    var part = new Partition(source.part.spaceId(), id("test-receiver-" + UUID.randomUUID()),
        source.part.version(), source.part.stageId(), source.part.partitionId());
    // 仅标识测试自有的完整事件模式和临时接收器，不引用工作台目标目录或伪造目录审批。
    var local = new ExecutionPlan.HttpReceipt(id("alarm-test"), new Revision("1"),
        EventStateCodec.digest(List.of("test-contract", request.fingerprint(), source.node.packageDigest(), "out")));
    peer = new PowerHttpIT.Peer(Files.createDirectory(root.resolve("receiver")), local, false, true);
    try {
      endpoint = new DeliveryEndpoint.Http(peer.lookupClient());
      binding = new DeliveryJournal.Binding(part, source.part.stageId(), id("out"), local.targetId(),
          local.bindingRevision());
      scope = EventStateCodec.digest(List.of("test-alarm-receiver", source.part, binding, local,
          endpoint.client().binding().endpoint()));
      copy = new AlarmTestLog(kafka, archive, part, request.format(), scope, true);
      try {
        open();
      } catch (Exception | Error failure) {
        copy.close();
        throw failure;
      }
    } catch (Exception | Error failure) {
      peer.close();
      throw failure;
    }
  }

  private void open() {
    if (receipts != null) receipts.close();
    receipts = DeliveryJournal.open(settings, log, copy.origin, ++epoch, this);
    try {
      // 允许两条在途，避免靠单条配额碰巧挡住恢复，实际顺序必须由同一业务键保证。
      var limits = new TargetDelivery.Limits(2, 1048576);
      queue = new TargetDelivery(receipts, this, limits,
          Map.of(binding, new TargetDelivery.Route(endpoint, limits, limits)));
    } catch (RuntimeException | Error failure) {
      receipts.close();
      throw failure;
    }
  }

  @Override public void requireWriter(long actual) {
    if (revoked || actual != epoch || !copy.journal.current().head().partition().equals(binding.partition()))
      throw new SecurityException("TEST_RECEIVER_DENIED");
  }

  @Override public void requireDelivery(DeliveryJournal.Binding key, DeliveryEndpoint remote,
                                        TargetDelivery.Operation operation) {
    requireWriter(epoch);
    if (!binding.equals(key) || endpoint != remote) throw new SecurityException("TEST_RECEIVER_DENIED");
  }

  @Override public Lookup lookup(Boundary ref) { return copy.journal.lookup(ref); }
  @Override public RuntimeCommit committed(Boundary ref) { return copy.journal.committed(ref); }

  @Override public byte[] read(Target target) {
    assertEquals(binding.targetId(), target.targetId());
    assertEquals(binding.bindingVersion(), target.bindingVersion());
    return archive.read(target.payloadDigest());
  }

  @Override public int size(Target target) { return read(target).length; }

  @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
    requireWriter(epoch);
    assertEquals(1, additions.items());
    assertEquals(1, frame.calculations().size());
    var result = frame.calculations().get(0).results().get(0);
    assertEquals(binding.nodeId(), result.nodeId());
    assertEquals(binding.portId(), result.portId());
    assertEquals(1, result.targets().size());
    var target = result.targets().get(0);
    assertEquals(result.resultKey(), target.payloadRef());
    assertEquals(additions.bytes(), size(target));
  }

  /** 从同一上游确认头按原顺序取得交接并核原文。传输信封和业务 eventId 是两种身份。 */
  private EventRecord append(int index, String transition, long effective, long evidence) {
    var original = source.original(index);
    assertEquals(1, original.routes().size());
    var transfer = original.routes().get(0);
    assertEquals(id("mapping"), transfer.route().destinationStage());
    var event = source.interval(transfer);
    assertEquals("alarm-event", event.recordKind());
    assertEquals(new TextValue("U01"), event.entityKey());
    assertEquals(effective, event.eventTime().instant().toEpochMilli());
    var fields = event.payload().values();
    assertEquals(new TextValue(transition), fields.get("transition"));
    assertEquals(evidence, ((TimestampValue) fields.get("evidenceTime")).instant().toEpochMilli());
    var key = id(((TextValue) fields.get("eventId")).value());
    var text = EventPartition.EVENTS.encode(event);
    assertEquals(source.outputs().get(index), text);
    var raw = text.getBytes(UTF_8);
    assertEquals(transfer.route().payloadDigest(), PackageDigest.ofBytes(raw));
    var target = new Target(binding.targetId(), binding.bindingVersion(), key, transfer.route().payloadDigest());
    archive.retain(target.payloadDigest(), raw);

    var owner = copy.journal.current();
    assertEquals(index, owner.head().commitSeq());
    var input = CODEC.write(transfer).getBytes(UTF_8);
    var digest = PackageDigest.ofBytes(input);
    archive.retain(digest, input);
    var state = new ManagedTimeHost.Snapshot(binding.partition(), Map.of(), 0, 0, 0, null);
    var image = EventStateCodec.bytes(EventStateCodec.of(scope, state, 0, List.of(text)));
    var result = new RuntimeCommit.Result(binding.nodeId(), binding.portId(), key, new Revision("1"),
        effective, null, List.of(target));
    var frame = new RuntimeCommit(2, owner.head(), owner.ownerEpoch(), owner.permitId(), index + 1L,
        List.of(new Input(EventPartition.INPUT, index, index + 1L, digest)), owner.stateFormat(),
        PackageDigest.ofBytes(image), List.of(),
        List.of(new Calculation(transfer.originalKey(), null, transfer.triggerId(), List.of(result))), List.of());
    var reservation = queue.reserve(frame, owner);
    assertTrue(queue.poll(binding, SEND).isEmpty());
    var head = copy.journal.append(frame, image, this::read).head();
    assertEquals(reservation.original(), head);
    assertEquals(Decision.RESTORE_COMMITTED, queue.scan(head));
    assertEquals(frame, committed(head));
    var anchor = receipts.anchor();
    assertEquals(Decision.RESTORE_COMMITTED, queue.scan(head));
    assertEquals(anchor, receipts.anchor());
    assertEquals(index + 1, receipts.items(binding, 0, 3).size());
    // 只预检候选，同一业务事件重现不增责，换正文不得通过。此处没有追加第三条或生成提交证明。
    assertTrue(receipts.preview(repeated(frame, head, target)).additions().isEmpty());
    var changed = new Target(target.targetId(), target.bindingVersion(), key, PackageDigest.ofBytes(input));
    assertEquals("DELIVERY_CONTENT_CONFLICT", assertThrows(IllegalStateException.class,
        () -> receipts.preview(repeated(frame, head, changed))).getMessage());
    assertEquals(anchor, receipts.anchor());
    return event;
  }

  private RuntimeCommit repeated(RuntimeCommit frame, Boundary head, Target target) {
    var cause = frame.calculations().get(0);
    var row = cause.results().get(0);
    var result = new RuntimeCommit.Result(row.nodeId(), row.portId(), row.resultKey(), row.revision(),
        row.effectiveAtMillis(), row.finalizedAtMillis(), List.of(target));
    var next = new Input(EventPartition.INPUT, head.commitSeq(), head.commitSeq() + 1,
        frame.inputs().get(0).inputDigest());
    return new RuntimeCommit(2, head, frame.ownerEpoch(), frame.permitId(), head.commitSeq() + 1, List.of(next),
        frame.stateFormat(), frame.stateDigest(), List.of(),
        List.of(new Calculation(cause.key(), null, cause.triggerId(), List.of(result))), List.of());
  }

  void loseTrigger(long base) throws Exception {
    append(0, "TRIGGERED", base + 60000, base + 55000);
    var result = queue.poll(binding, SEND).orElseThrow();
    assertEquals(UNKNOWN, result.evidence().finding());
    trigger = result.attempt();
    assertNull(trigger.confirmation());
    assertEquals(trigger, attempt(0));
    assertEquals(trigger.effectId().value(), Files.readString(peer.store.resolve("lost-receipt")));
    assertEquals(List.of(request(trigger)), peer.rows("put-requests"));
    assertEquals(List.of(trigger.effectId().value()), peer.rows("applied"));
    received(0, trigger);
    assertTrue(peer.rows("lookup-requests").isEmpty());
    assertEquals(copy.origin, receipts.releaseThrough());
  }

  void queueRecovery(long base) throws Exception {
    var recovery = append(1, "RECOVERED", base + 105000, base + 100000);
    var first = EventPartition.EVENTS.decode(source.outputs().get(0)).payload().values();
    assertEquals(first.get("episodeId"), recovery.payload().values().get("episodeId"));
    assertNotEquals(first.get("eventId"), recovery.payload().values().get("eventId"));
    waiting();
    open();
    assertThrows(SecurityException.class, () -> requireWriter(epoch - 1));
    var wrong = new DeliveryJournal.Binding(binding.partition(), binding.nodeId(), binding.portId(),
        binding.targetId(), new Revision("2"));
    assertThrows(SecurityException.class, () -> requireDelivery(wrong, endpoint, SEND));
    waiting();
    revoked = true;
    assertThrows(SecurityException.class, () -> queue.poll(binding, SEND));
    assertThrows(SecurityException.class, () -> queue.poll(binding, LOOKUP));
    revoked = false;
    assertTrue(peer.rows("lookup-requests").isEmpty());

    var blocked = queue.poll(binding, LOOKUP).orElseThrow();
    assertEquals(trigger, blocked.attempt());
    assertEquals(UNKNOWN, blocked.evidence().finding());
    assertEquals(List.of(trigger.effectId().value()), peer.rows("blocked"));
    waiting();
  }

  private void waiting() throws Exception {
    var pending = receipts.progress(binding);
    assertEquals(1, pending.pending());
    assertEquals(1, pending.inFlight());
    assertEquals(0, pending.confirmed());
    assertEquals(1, queue.status(binding).unknown());
    assertEquals(copy.origin, receipts.releaseThrough());
    assertEquals(trigger, attempt(0));
    assertTrue(receipts.items(binding, 1, 1).get(0).attempts().isEmpty());
    assertTrue(queue.poll(binding, SEND).isEmpty());
    assertEquals(List.of(request(trigger)), peer.rows("put-requests"));
    assertEquals(List.of(trigger.effectId().value()), peer.rows("applied"));
  }

  void resolve(String mode) throws Exception {
    waiting();
    Files.createFile(peer.store.resolve("lookup-resumed"));
    var lookup = queue.poll(binding, LOOKUP).orElseThrow();
    assertEquals(trigger, lookup.attempt());
    assertEquals(CONFIRMED, lookup.evidence().finding());
    var confirmed = attempt(0);
    assertNotNull(confirmed.confirmation());
    assertEquals(confirmed, trigger.reconcile(confirmed));
    assertEquals(trigger.committed(), receipts.releaseThrough());
    assertEquals(List.of(request(trigger)), peer.rows("put-requests"));

    var next = queue.poll(binding, SEND).orElseThrow();
    assertEquals(CONFIRMED, next.evidence().finding());
    var recovery = attempt(1);
    assertNotNull(recovery.confirmation());
    assertEquals(recovery, next.attempt().reconcile(recovery));
    assertNotEquals(trigger.effectId(), recovery.effectId());
    var anchor = receipts.anchor();
    receipts.reconcile(confirmed);
    receipts.reconcile(recovery);
    assertEquals(anchor, receipts.anchor());
    open();
    assertEquals(confirmed, attempt(0));
    assertEquals(recovery, attempt(1));
    assertEquals(2, receipts.items(binding, 0, 3).size());
    assertEquals(2, queue.status(binding).confirmed());
    assertEquals(0, queue.backlog().items());
    assertEquals(copy.journal.current().head(), receipts.releaseThrough());
    assertTrue(queue.poll(binding, LOOKUP).isEmpty());
    assertTrue(queue.poll(binding, SEND).isEmpty());
    assertEquals(List.of(request(trigger), request(recovery)), peer.rows("put-requests"));
    assertEquals(List.of(trigger.effectId().value(), trigger.effectId().value()), peer.rows("lookup-requests"));
    assertEquals(List.of(trigger.effectId().value(), recovery.effectId().value()), peer.rows("applied"));
    assertTrue(peer.rows("conflicts").isEmpty());
    received(0, confirmed);
    received(1, recovery);
    verifyReceiver(mode, recovery);
  }

  /** 按接收器原始顺序核两次查证的实际请求。报告只保留已与原尝试逐项比对的字段。 */
  private void verifyReceiver(String mode, RuntimeDelivery recovery) throws Exception {
    assertTrue(Set.of("local", "external").contains(mode));
    var rows = Files.readAllLines(peer.store.resolve("receipt-events.tsv"));
    assertEquals(4, rows.size());
    var report = new ArrayList<String>();
    for (int i = 0; i < rows.size(); i++) {
      var fields = rows.get(i).split("\t", -1);
      assertEquals(10, fields.length);
      var original = i == 3 ? recovery : trigger;
      var operation = i == 0 || i == 3 ? "PUT" : "GET";
      var finding = List.of("MOVE", "BLOCKED", "FOUND", "MOVE").get(i);
      assertEquals(operation, fields[0]);
      assertEquals(finding, fields[1]);
      assertEquals(binding.targetId().value(), fields[2]);
      assertEquals(original.effectId().value(), fields[3]);
      assertEquals(original.attemptId().value(), fields[4]);
      assertEquals(original.target().payloadDigest().value(), fields[5]);
      long received = Long.parseLong(fields[6]);
      assertTrue(received > 0);
      report.add(String.join("\t", mode, operation, finding, fields[3], fields[4], fields[5],
          Long.toString(received)));
    }
    Files.write(Path.of("target/alarm-receipt-" + mode + ".tsv"), report, UTF_8);
  }

  private RuntimeDelivery attempt(int index) {
    var item = receipts.items(binding, index, 1).get(0);
    assertEquals(1, item.attempts().size());
    var original = item.attempts().get(0);
    assertNull(original.exclusionProof());
    var delivery = original.delivery();
    assertEquals(1, delivery.attemptNo());
    assertEquals(copy.journal.reference(index + 1L), delivery.committed());
    CODEC.requireDelivery(committed(delivery.committed()), lookup(delivery.committed()), delivery);
    return delivery;
  }

  private String request(RuntimeDelivery delivery) {
    return delivery.effectId().value() + " " + delivery.attemptId().value();
  }

  private void received(int index, RuntimeDelivery delivery) throws Exception {
    var file = peer.store.resolve(delivery.effectId().value() + ".effect");
    var bytes = Files.readAllBytes(file);
    delivery.target().requirePayload(bytes);
    assertArrayEquals(source.outputs().get(index).getBytes(UTF_8), bytes);
    assertEquals(delivery.target().payloadRef().value(), ((TextValue) EventPartition.EVENTS
        .decode(new String(bytes, UTF_8)).payload().values().get("eventId")).value());
  }

  @Override public void close() throws Exception {
    try (peer; copy) { receipts.close(); }
  }
}
