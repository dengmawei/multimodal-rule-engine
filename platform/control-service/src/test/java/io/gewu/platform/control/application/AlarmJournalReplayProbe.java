package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.AlarmDeliveryEvidence.*;
import io.gewu.platform.control.application.AlarmDeliveryEntries.Prefix;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.client.ControlJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只读本次 Worker 夹具文件。两模块独立编译，不加载 Worker 类、不签新许可或发送请求。 */
class AlarmJournalReplayProbe {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private record Scope(Boundary origin, PackageDigest graph, Identity group, ExecutionPlan.HttpReceipt target,
                       PackageDigest endpoint) {}
  private record Issued(WorkerPreparation.Command command, AlarmChannel.Start start,
                        AssetBindingSnapshot.SnapshotRef ref, String snapshot) {}
  private record Event(String format, Boundary start, long sequence, long epoch,
                       String kind, String message, Identity exclusionProof) {}
  // 原双模式没有签发摘要。先独立核实原记录，不将缺 Start 的动作解码为可交给控制账的 Proof。
  private record Action(String kind, PackageDigest startDigest, long epoch, Journal journal, Request request,
                        Identity envelope, RuntimeDelivery delivery, Anchor previous, Anchor anchor) {}
  private record Sample(String mode, ExecutionPlanCodec.Frozen plan, Issued issued, Scope scope,
                        Journal compute, Journal delivery, List<String> frames, List<String> records,
                        List<String> payloads, List<Action> actions, Boundary head, Anchor tail) {}
  private record Original(RuntimeCommit frame, Lookup decision, Identity envelope) {}
  private record Replay(List<Original> frames, List<Long> grants, String lastKind) {}

  private static Sample load(String mode) throws Exception {
    var sample = UUID.fromString(System.getProperty("alarm.sample"));
    var bytes = Files.readAllBytes(Path.of("../worker-service/target", "alarm-journal-" + sample + "-" + mode + ".json"));
    var result = WorkerPreparationCodec.read(bytes, Sample.class);
    check(Arrays.equals(bytes, write(result).getBytes(UTF_8)) && mode.equals(result.mode()), "SAMPLE_MISMATCH");
    return result;
  }

  private static void check(boolean ok, String reason) {
    if (!ok) throw new IllegalStateException(reason);
  }

  private static <T extends RuntimeMessage> T message(String raw, Class<T> type) {
    T value = CODEC.read(raw, type);
    check(raw.equals(CODEC.write(value)), "NON_CANONICAL_RUNTIME");
    return value;
  }

  private static Identity verifyPayload(Sample sample, RuntimeCommit frame, int index) {
    var raw = sample.payloads().get(index);
    var event = EVENTS.decode(raw);
    var scope = sample.scope();
    var route = frame.handoffs().get(0);
    var calculation = frame.calculations().get(route.calculationIndex());
    var result = calculation.results().get(0);
    var target = result.targets().get(0);
    var group = new BusinessKey(new Identity("groups"), scope.group());
    check("mapping".equals(route.destinationStage().value()) && "p0".equals(route.destinationPartition().value())
        && group.equals(route.destinationKey()) && group.equals(calculation.key())
        && "sustained-alarm".equals(result.nodeId().value()) && "out".equals(result.portId().value())
        && event.eventId().equals(result.resultKey()) && !target.payloadRef().equals(event.eventId())
        && scope.target().targetId().equals(target.targetId())
        && scope.target().bindingRevision().equals(target.bindingVersion())
        && target.payloadDigest().equals(route.payloadDigest())
        && PackageDigest.ofBytes(raw.getBytes(UTF_8)).equals(target.payloadDigest())
        && raw.equals(EVENTS.encode(event)), "PAYLOAD_CONFLICT");
    EVENTS.requireContract(event, AlarmPlan.deliveryContract());
    var fields = event.payload().values();
    check(new PublicValue.TextValue(target.payloadRef().value()).equals(fields.get("eventId"))
        && new PublicValue.TextValue(scope.group().value()).equals(event.entityKey())
        && new PublicValue.TextValue(scope.origin().partition().runScope().value()).equals(fields.get("runScope"))
        && new PublicValue.TextValue(index == 0 ? "TRIGGERED" : "RECOVERED").equals(fields.get("transition"))
        && fields.get("episodeId") instanceof PublicValue.TextValue
        && fields.get("episodeId").equals(EVENTS.decode(sample.payloads().get(0)).payload().values().get("episodeId")),
        "EVENT_CONFLICT");
    long at = event.eventTime().instant().toEpochMilli();
    check(at == result.effectiveAtMillis(), "EVENT_TIME_CONFLICT");
    if (sample.issued() != null)
      check(at == 1798336800000L + (index == 0 ? 110000 : 200000), "FIXED_CLOCK_CONFLICT");
    return result.resultKey();
  }

  /** 从原 GRANT、两阶段 SCAN、RESERVE 和 CONFIRM 规范字节逐条重算，不以导出动作表决定日志内容。 */
  private static Replay replay(Sample sample) {
    var plan = ExecutionPlanCodec.read(sample.plan());
    var origin = sample.scope().origin();
    var physical = sample.compute();
    check(plan.planFingerprint().equals(sample.scope().graph()) && plan.alarmDelivery().equals(sample.scope().target())
        && origin.frameDigest().equals(PackageDigest.ofBytes(write(List.of("isolated-alarm-log",
            plan.planFingerprint(), origin.partition(), physical.cluster(), physical.topicId(),
            physical.topic(), physical.partition())).getBytes(UTF_8))), "GRAPH_OR_ORIGIN_CONFLICT");
    check(sample.actions().size() == 4 && sample.payloads().size() == 2, "ACTION_COUNT");
    var frames = new ArrayList<Original>();
    var queue = new ArrayDeque<Original>();
    var grants = new ArrayList<Long>();
    var digest = origin.frameDigest();
    var scanned = origin;
    Boundary unresolved = null;
    RuntimeDelivery held = null;
    Anchor previous = null;
    long epoch = 0;
    int claimed = 0;
    int observed = 0;
    String lastKind = null;
    for (int index = 0; index < sample.records().size(); index++) {
      var raw = sample.records().get(index);
      var event = read(raw.getBytes(UTF_8), Event.class);
      check(raw.equals(write(event)) && "worker-delivery-v1".equals(event.format())
          && event.start().equals(origin) && event.sequence() == index + 1L && event.exclusionProof() == null,
          "JOURNAL_GAP");
      digest = PackageDigest.ofBytes((digest.value() + raw).getBytes(UTF_8));
      lastKind = event.kind();
      if ("GRANT".equals(lastKind)) {
        check(event.epoch() > epoch && event.message() == null, "GRANT_CONFLICT");
        epoch = event.epoch();
        grants.add(epoch);
        continue;
      }
      check(epoch != 0 && event.epoch() == epoch, "EPOCH_CONFLICT");
      if ("SCAN".equals(lastKind)) {
        var answer = message(event.message(), Lookup.class);
        var ref = answer.requested();
        check(ref.commitSeq() == scanned.commitSeq() + 1 && ref.partition().equals(origin.partition()), "SCAN_GAP");
        if (unresolved == null) {
          check(answer.outcome() == Outcome.UNKNOWN, "MISSING_INTENT");
          unresolved = ref;
          continue;
        }
        check(unresolved.equals(ref) && answer.outcome() == Outcome.COMMITTED, "COMMIT_UNPROVEN");
        check(frames.size() < sample.frames().size(), "MISSING_FRAME");
        var frame = message(sample.frames().get(frames.size()), RuntimeCommit.class);
        check(frame.predecessor().equals(scanned) && ref.equals(CODEC.reference(frame)), "FRAME_CONFLICT");
        if (sample.issued() != null) {
          var start = sample.issued().start();
          var grant = start.deliveryWriter();
          frame.requireAppend(new Authority(scanned, grant.epoch(), grant.permit(),
              Map.of(new Identity("input"), scanned.commitSeq()), grant.format(), null));
          start.requireTargets(frame);
        }
        var outputs = frame.calculations().stream().flatMap(c -> c.results().stream()).toList();
        check(outputs.size() <= 1 && outputs.size() == frame.handoffs().size()
            && (outputs.isEmpty() || outputs.get(0).targets().size() == 1 && claimed < 2), "RESPONSIBILITY_CONFLICT");
        var item = new Original(frame, answer, outputs.isEmpty() ? null : verifyPayload(sample, frame, claimed++));
        frames.add(item);
        if (item.envelope() != null) queue.add(item);
        scanned = ref;
        unresolved = null;
        continue;
      }

      check(unresolved == null && !queue.isEmpty() && observed < 4, "NO_COMMITTED_ITEM");
      var original = queue.element();
      var attempt = message(event.message(), RuntimeDelivery.class);
      CODEC.requireDelivery(original.frame(), original.decision(), attempt);
      check(attempt.attemptNo() == 1, "REPEATED_ATTEMPT");
      if ("RESERVE".equals(lastKind)) {
        check(held == null && attempt.confirmation() == null, "RESERVE_CONFLICT");
        held = attempt;
      } else {
        check("CONFIRM".equals(lastKind) && held != null && attempt.confirmation() != null
            && held.reconcile(attempt).equals(attempt), "CONFIRM_CONFLICT");
        queue.remove();
        held = null;
      }

      var action = sample.actions().get(observed);
      var anchor = action.anchor();
      var release = queue.isEmpty() ? scanned : queue.element().frame().predecessor();
      check(action.kind().equals(lastKind) && action.epoch() == epoch && sample.delivery().equals(action.journal())
          && Objects.equals(previous, action.previous()) && original.envelope().equals(action.envelope())
          && action.request().sequence() == observed / 2 + 1
          && action.request().frame().equals(attempt.committed())
          && action.request().attemptId().equals(attempt.attemptId()) && action.delivery().equals(attempt),
          "ACTION_CONFLICT");
      check(anchor.sequence() == event.sequence() && digest.equals(anchor.digest()) && scanned.equals(anchor.scanned())
          && release.equals(anchor.releaseThrough()), "ANCHOR_CONFLICT");
      previous = anchor;
      observed++;
    }
    var tail = sample.tail();
    check(held == null && queue.isEmpty() && unresolved == null && observed == 4 && claimed == 2
        && frames.size() == sample.frames().size() && scanned.equals(sample.head())
        && sample.records().size() == tail.sequence() && digest.equals(tail.digest())
        && scanned.equals(tail.scanned()) && scanned.equals(tail.releaseThrough()), "TAIL_UNPROVEN");
    return new Replay(List.copyOf(frames), List.copyOf(grants), lastKind);
  }

  /** 无原签发即停止。只有来源、图、固定会话和日志全部一致，才解码由 Worker 原件产生的动作。 */
  private static List<Proof> proofs(Sample sample, Replay replay) {
    var issued = sample.issued();
    check(issued != null, "START_MISSING");
    var start = issued.start();
    var command = issued.command();
    start.receipt().require(command);
    var assets = new AssetBindingSnapshotJsonCodec().read(issued.snapshot(), issued.ref(),
        new AssetBindingSnapshot.ReadScope(issued.ref().spaceId(), Set.of(issued.ref().groupId())));
    start.requireSource(assets);
    var writer = start.deliveryWriter();
    var storage = start.storage();
    var journal = Journal.of(start);
    var plan = ExecutionPlanCodec.read(sample.plan());
    check(command.planPayload().equals(sample.plan().payload()) && command.planPayloadDigest().equals(sample.plan().digest().value())
        && command.graphId().equals(start.delivery().graphId()) && command.graphRevision().equals(start.delivery().graphRevision())
        && command.runScope().equals(writer.origin().partition().runScope().value())
        && storage.planFingerprint().equals(plan.planFingerprint().value())
        && assets.ref().contentDigest().equals(plan.nodes().get(0).connector().descriptorDigest())
        && start.delivery().target().equals(sample.scope().target())
        && start.delivery().groupId().equals(sample.scope().group())
        && start.delivery().endpointDigest().equals(sample.scope().endpoint())
        && WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(start.receipt().state())
        && writer.origin().equals(sample.scope().origin()) && writer.index() == 2
        && journal.equals(sample.delivery()) && new Journal(journal.cluster(), journal.topic(), journal.topicId(),
             writer.index() * 2).equals(sample.compute())
        && replay.grants().equals(List.of(writer.deliveryEpoch())), "DISPATCH_CONFLICT");
    var verified = new ArrayList<Proof>();
    for (var action : sample.actions()) {
      check(start.digest().equals(action.startDigest()) && action.epoch() == writer.deliveryEpoch(), "LEASE_CONFLICT");
      verified.add(read(write(action).getBytes(UTF_8), Proof.class));
    }
    return List.copyOf(verified);
  }

  @Test void twoOriginalModesRemainIneligible() throws Exception {
    for (var mode : List.of("local", "external")) {
      var sample = load(mode);
      var replay = replay(sample);
      assertEquals(4, replay.frames().size());
      assertEquals(0, sample.compute().partition());
      assertEquals(0, sample.delivery().partition());
      assertNotEquals(sample.compute().topicId(), sample.delivery().topicId());
      assertEquals(List.of(1L, 2L, 3L, 4L, 5L), replay.grants());
      assertEquals(List.of(2L, 4L, 4L, 4L), sample.actions().stream().map(Action::epoch).toList());
      assertTrue(sample.actions().stream().allMatch(action -> action.startDigest() == null));
      assertEquals("GRANT", replay.lastKind());
      assertEquals(sample.actions().get(3).anchor().sequence() + 1, sample.tail().sequence());
      assertEquals("START_MISSING", assertThrows(IllegalStateException.class, () -> proofs(sample, replay)).getMessage());
    }
  }

  @Test void fixedLeaseFeedsTheControlPrefixWithoutReissuingAnyAttempt() throws Exception {
    var sample = load("fixed");
    var replay = replay(sample);
    var records = proofs(sample, replay);
    assertEquals(11, replay.frames().size());
    assertEquals("CONFIRM", replay.lastKind());
    assertEquals(sample.tail(), records.get(3).anchor());
    assertEquals(2, records.stream().map(p -> p.delivery().effectId()).distinct().count());
    assertEquals(2, records.stream().map(p -> p.delivery().attemptId()).distinct().count());
    consume(sample, replay, records);
  }

  /** 只隔离单表存取。原批按日志读到的提交结论登记，正式明细生成、校验、顺序及追加走控制代码。 */
  private static void consume(Sample sample, Replay replay, List<Proof> records) {
    var start = sample.issued().start();
    var origin = sample.scope().origin();
    var partition = PartitionAuthority.key(origin.partition());
    var db = mock(RunTransferMapper.class);
    var rows = new TreeMap<Long, AlarmEntry>();
    when(db.alarmDetails(eq(partition), anyLong(), anyInt())).thenAnswer(call ->
        rows.tailMap(call.getArgument(1, Long.class), false).values().stream()
            .limit(call.getArgument(2, Integer.class)).toList());
    when(db.insertAlarmEntries(eq(partition), anyList())).thenAnswer(call -> {
      List<AlarmEntry> batch = call.getArgument(1);
      batch.forEach(row -> assertNull(rows.put(row.entryNo(), row)));
      return batch.size();
    });
    when(db.decideAlarmEntries(eq(partition), anyString(), anyList())).thenAnswer(call -> {
      List<AlarmEntry> batch = call.getArgument(2);
      batch.forEach(row -> assertEquals("CANDIDATE", rows.put(row.entryNo(), row).entryState()));
      return batch.size();
    });
    when(db.appendAlarmEvidence(eq(partition), any(), anyString())).thenAnswer(call -> {
      AlarmEntry row = call.getArgument(1);
      return rows.replace(row.entryNo(), row, new Change(row, call.getArgument(2)).appended()) ? 1 : 0;
    });

    var prefix = new Prefix(0, 0, origin.frameDigest());
    int index = 0;
    for (var original : replay.frames()) {
      var frame = original.frame();
      var ref = original.decision().requested();
      var register = new AlarmDeliveryEntries(db, start, null);
      register.collect(frame, ref);
      register.verify(prefix, null);
      prefix = register.register();
      var prior = Map.of("input", frame.predecessor().commitSeq());
      var next = Map.of("input", frame.commitSeq());
      var entries = new AlarmDeliveryEntries(db, start, null);
      entries.verify(prefix, new PartitionAuthority.Attempt(frame.predecessor(), ref, prior, next, Outcome.UNKNOWN));
      prefix = entries.decide(new PartitionAuthority.Attempt(frame.predecessor(), ref, prior, next,
          original.decision().outcome()));
      while (index < records.size() && records.get(index).anchor().scanned().equals(ref)) {
        var proof = records.get(index++);
        var change = new AlarmDeliveryEntries(db, start, proof);
        change.verify(prefix, null);
        assertEquals(proof.kind() == Kind.RESERVE ? State.UNKNOWN : State.CONFIRMED, change.evidence.result());
        prefix = change.appendEvidence();
        var duplicate = new AlarmDeliveryEntries(db, start, proof);
        duplicate.verify(prefix, null);
        assertNull(duplicate.evidence.change());
        assertEquals(change.evidence.result(), duplicate.evidence.result());
      }
    }
    assertEquals(4, index);
    var finalRows = new AlarmDeliveryEntries(db, start, null);
    finalRows.verify(prefix, null);
    assertEquals(2, finalRows.evidence.confirmed());
    assertEquals(0, finalRows.evidence.unknown());
    assertNull(finalRows.evidence.firstOpen());
    assertEquals(sample.tail(), finalRows.evidence.lastConfirmed().anchor());
    verify(db, times(4)).appendAlarmEvidence(eq(partition), any(), anyString());
  }

  private static Sample changed(Sample source, List<String> frames, List<String> records, List<Action> actions) {
    return new Sample(source.mode(), source.plan(), source.issued(), source.scope(), source.compute(), source.delivery(),
        frames, records, source.payloads(), actions, source.head(), source.tail());
  }

  @Test void missingOrConflictingRecordsAreNeverFilledFromTheOtherCopy() throws Exception {
    var sample = load("fixed");
    var records = sample.records();
    var actions = sample.actions();
    assertEquals("TAIL_UNPROVEN", assertThrows(IllegalStateException.class, () -> replay(changed(sample,
        sample.frames(), records.subList(0, records.size() - 1), actions))).getMessage());
    var gap = new ArrayList<>(records);
    gap.remove(1);
    assertEquals("JOURNAL_GAP", assertThrows(IllegalStateException.class, () ->
        replay(changed(sample, sample.frames(), gap, actions))).getMessage());
    assertEquals("MISSING_FRAME", assertThrows(IllegalStateException.class, () ->
        replay(changed(sample, sample.frames().subList(0, 10), records, actions))).getMessage());
    var wrong = new ArrayList<>(actions);
    Collections.swap(wrong, 0, 2);
    assertEquals("ACTION_CONFLICT", assertThrows(IllegalStateException.class, () ->
        replay(changed(sample, sample.frames(), records, wrong))).getMessage());
    var last = actions.get(3);
    var stale = new ArrayList<>(actions);
    stale.set(3, new Action(last.kind(), last.startDigest(), last.epoch(), last.journal(), last.request(),
        last.envelope(), last.delivery(), last.previous(), actions.get(1).anchor()));
    assertEquals("ANCHOR_CONFLICT", assertThrows(IllegalStateException.class, () ->
        replay(changed(sample, sample.frames(), records, stale))).getMessage());
  }
}
