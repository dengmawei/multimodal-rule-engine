package io.gewu.examples.metershift;

import io.gewu.examples.metershift.ReportArchiveTest.Loaded;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.ReportIngress;
import io.gewu.platform.worker.ingress.StageInbox;
import java.util.*;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.ReportHost.*;
import static io.gewu.platform.worker.host.ManagedExchange.Publication.FIRST_TAKEOVER;
import static org.junit.jupiter.api.Assertions.*;

/** 计算批保留真实输入前缀供回放，班报和日报只消费各自的授权日志。日志介质与授权方均为内存夹具。 */
final class ReportExchange implements AutoCloseable {
  private static final Identity VERSION = id("meter-input-replay-v1");
  private static final Partition FROM = part(PARTITION.stageId());
  private static final Permit WRITER = new Permit(FROM, 1, id("meter-writer"));
  private static final long CUTOFF = 29_100_000, LATE = 29_160_000;
  final Lane shift;
  final Lane day;
  private final PartitionJournal producer;

  private static Partition part(Identity stage) {
    return new Partition(PARTITION.spaceId(), PARTITION.runScope(), PARTITION.version(), stage, PARTITION.partitionId());
  }

  ReportExchange(OperatorPlanAdmission.Compiled plan, Loaded delta, Loaded shifts, Loaded daily) {
    shift = new Lane(plan, delta, shifts, 0);
    day = new Lane(plan, delta, daily, 2);
    assertEquals(shift.edge.producerStart(), day.edge.producerStart());
    producer = new InMemoryJournal().open(shift.edge.producerStart(), VERSION, WRITER);
    shift.open();
    day.open();
  }

  private List<StageInput> downstream(List<Emission> outputs) {
    var messages = new ArrayList<StageInput>();
    for (var lane : List.of(shift, day)) {
      for (int i = 0; i < outputs.size(); i++) {
        var emission = outputs.get(i);
        assertEquals("out", emission.port());
        if (i > 0) assertEquals(outputs.get(0).trigger(), emission.trigger());
        messages.add(lane.edge.send(emission, i));
      }
    }
    return messages;
  }

  // 每个输入和有序进度都写入原批，重放只需该批的原帧，无需另造输入或复制算子私有状态。
  void commit(Event event, Result result) {
    var step = new Step(event.position(), event.kind(), event.trigger(), event.source(),
        List.of(), List.of(), downstream(result.outputs()), List.of());
    var batch = new PartitionBatch(WRITER, producer.head(), id("input-" + event.position()), VERSION, List.of(step));
    assertEquals(Outcome.COMMITTED, producer.submit(batch).outcome());
    assertEquals(batch.reference().result(), producer.head());
    if (result.outputs().isEmpty()) {
      for (var lane : List.of(shift, day))
        assertEquals(DerivedInbox.Progress.SCANNED, lane.advance(Frame.decode(event.source()).recordedAtMillis()));
    }
  }

  Snapshot restoreProducer(ManagedTimeHost fresh) {
    var state = fresh.empty();
    for (long seq = 1; seq <= producer.head().commitSeq(); seq++) {
      var batch = producer.committed(seq);
      assertEquals(Outcome.COMMITTED, producer.lookup(batch.reference()).outcome());
      var step = batch.steps().get(0);
      var next = fresh.apply(state, new Event(step.position(), step.kind(), step.trigger(), step.source()));
      assertEquals(step.downstream(), downstream(next.outputs()));
      state = next.state();
    }
    return state;
  }

  final class Lane implements DerivedInbox.Authority, AutoCloseable {
    private final Loaded report;
    private final ManagedExchange edge;
    private final Partition target;
    private final Boundary start;
    private final int base;
    private final InMemoryJournal storage = new InMemoryJournal();
    private final Set<DerivedInbox.Seal> issued = new HashSet<>();
    private Permit owner;
    private PartitionBatch retained;
    private PartitionJournal log;
    private DerivedInbox inbox;
    private ManagedTimeHost host;
    private long position;
    Snapshot state;
    final List<OutputRecord> results = new ArrayList<>();

    Lane(OperatorPlanAdmission.Compiled plan, Loaded delta, Loaded report, int base) {
      this.report = report;
      this.base = base;
      var key = report.node().nodeId();
      target = part(key);
      var node = delta.node();
      var exchange = id("delta-" + key.value());
      var grant = new ManagedExchange.Grant(plan.fingerprint(), exchange, FROM, target, node.packageDigest(),
          node.configFingerprint(), ReportIngress.ROUTE, FIRST_TAKEOVER);
      edge = new ManagedExchange(plan, grant);
      start = edge.inboxStart(part(id("inbox-" + key.value())));
      assertEquals("DERIVED_GRANT_MISMATCH", assertThrows(IllegalArgumentException.class,
          () -> new ManagedExchange(plan, new ManagedExchange.Grant(plan.fingerprint(), exchange, FROM, target,
              report.node().packageDigest(), node.configFingerprint(), grant.branch(), FIRST_TAKEOVER))).getMessage());
      assertThrows(IllegalArgumentException.class, () -> edge.inboxStart(target));
    }

    @Override public void requireAccess(ManagedExchange.Grant grant, Permit writer, Permit reader) {
      if (!edge.grant().equals(grant) || !WRITER.equals(writer) || !owner.equals(reader))
        throw new SecurityException("UNAUTHORIZED_INBOX");
    }

    @Override public void requireSeal(ManagedExchange.Grant grant, DerivedInbox.Seal seal) {
      if (!edge.grant().equals(grant) || !issued.contains(seal)) throw new SecurityException("UNTRUSTED_CUTOFF");
    }

    private void open() {
      long epoch = owner == null ? 1 : owner.ownerEpoch() + 1;
      owner = new Permit(start.partition(), epoch, id("reader-" + target.stageId().value() + "-" + epoch));
      log = storage.open(start, DerivedInbox.VERSION, owner);
      if (retained != null) assertEquals(Outcome.COMMITTED, log.lookup(retained.reference()).outcome());
      inbox = new DerivedInbox(edge, new StageInbox.Upstream(WRITER, producer), owner, log, this,
          Optional.ofNullable(retained), b -> retained = b);
      var node = report.node();
      var binding = new Binding(node, report.factory(), report.resources(), Map.of("in", report.input()),
          inbox, a -> RuntimeWindow.Phase.CLOSE_INTERVAL, d -> fail(d.toString()));
      var route = new Route(edge.grant().branch(), Mode.ORDERED, List.of(node.nodeId()), t -> { throw new AssertionError(); });
      var scope = new RuntimeCommit.Partition(target.spaceId(), target.runScope(), target.version(),
          target.stageId(), target.partitionId());
      host = new ManagedTimeHost(scope, JointReplay.LIMITS, JointReplay.TARGET, List.of(binding), List.of(route));
      if (state == null) state = host.empty();
    }

    // 允许已授权的持有者按原引用查证。恢复时从已提交前缀重建并比对快照与输出，禁止再次计入结果。
    void restart() {
      var priorOwner = owner;
      close();
      open();
      assertThrows(SecurityException.class, () -> requireAccess(edge.grant(), WRITER, priorOwner));
      var replay = host.empty();
      var restored = new ArrayList<OutputRecord>();
      for (long i = 0; i < position; i++) {
        var next = host.apply(replay, inbox.input(target, i).orElseThrow());
        next.outputs().forEach(e -> restored.add(e.value()));
        replay = next.state();
      }
      assertEquals(state, replay);
      assertEquals(results, restored);
      state = replay;
    }

    private DerivedInbox.Progress advance(long at) {
      return inbox.advance(at, b -> retained = b);
    }

    private void consume(Decision expected) {
      var message = inbox.input(target, position++).orElseThrow();
      var next = host.apply(state, message);
      assertEquals(expected, next.decision());
      assertEquals("MANAGED_INGRESS_ORDER", assertThrows(IllegalArgumentException.class,
          () -> host.apply(next.state(), message)).getMessage());
      for (var output : next.outputs()) {
        assertEquals(report.node().nodeId(), output.owner().nodeId());
        assertEquals(target.stageId(), output.owner().stageId());
        assertEquals(edge.grant().branch().subject(), output.owner().key().value());
        assertEquals("out", output.port());
        // 保留真实回调身份，班报/日报的 out 不得冒充表计 out。
        assertEquals("DERIVED_PRODUCER_MISMATCH", assertThrows(IllegalArgumentException.class,
            () -> edge.send(output, 0)).getMessage());
        results.add(output.value());
      }
      state = next.state();
    }

    void seal(long end, long at) {
      assertEquals(end + 5 * MINUTE, at);
      assertEquals(this == shift ? (issued.size() + 1) * SHIFT : DAY, end);
      assertEquals(DerivedInbox.Progress.EMPTY, advance(at));
      assertThrows(SecurityException.class, () -> inbox.seal(
          new DerivedInbox.Seal(producer.head(), at, DIGEST), at, b -> fail()));
      var proof = PlanningFingerprint.of("report-cutoff", List.of(start.frameDigest(), producer.head().frameDigest(),
          report.node().configFingerprint(), end, at));
      var seal = new DerivedInbox.Seal(producer.head(), at, proof);
      assertTrue(issued.add(seal));
      inbox.seal(seal, at, b -> retained = b);
      assertTrue(inbox.evidence(position).isEmpty());
      consume(Decision.CONTROL);
    }

    List<EventRecord> take(List<Emission> pair, long at) {
      var originals = new ArrayList<EventRecord>();
      var batch = producer.committed(producer.head().commitSeq());
      var inputs = batch.steps().get(0).downstream();
      assertEquals(4, inputs.size());
      boolean late = at == LATE;
      for (int i = 0; i < 2; i++) {
        // 首条迟到原件已落日志、回执丢失。换权后查原批，下一次 advance 必须只接管第二条。
        if (late && i == 0 && this == shift) {
          storage.after = b -> { throw new IllegalStateException("RECEIPT_LOST"); };
          assertThrows(PartitionJournal.Uncertain.class, () -> advance(at));
          assertEquals("DERIVED_QUERY_REQUIRED",
              assertThrows(IllegalStateException.class, () -> advance(at)).getMessage());
          storage.after = b -> {};
          restart();
          assertEquals(retained, log.committed(position + 1));
        } else {
          assertEquals(DerivedInbox.Progress.RECORDED, advance(at));
        }
        var proof = inbox.evidence(position).orElseThrow();
        var origin = proof.origin();
        assertEquals(batch.reference().result(), origin.batch());
        assertEquals(batch.writer().ownerEpoch(), origin.epoch());
        assertEquals(0, origin.step());
        assertEquals(base + i, origin.message());
        assertEquals(inputs.get(base + i), origin.item());
        assertEquals(position + 1, proof.sequence());
        assertEquals(at, proof.takenAtMillis());
        var original = proof.original();
        assertEquals(pair.get(i).value(), original.value());
        assertTrue(original.trace().isEmpty());
        originals.add(original);

        var frame = Frame.decode(inbox.input(target, position).orElseThrow().source());
        var event = inbox.decode(frame).get(0).event();
        assertEquals(id("delta"), event.trace().get("sourceNodeId"));
        assertEquals(id("out"), event.trace().get("sourcePortId"));
        assertEquals(original.payload(), event.payload());
        assertEquals(original.entityKey(), event.entityKey());
        assertEquals(original.quality(), event.quality());
        assertEquals(original.change(), event.change());
        if (late) {
          assertEquals(28_800_001, millis(original.eventTime()));
          assertEquals(LATE, millis(event.eventTime()));
          assertEquals(original.eventId(), event.trace().get("original"));
          assertNotEquals(original.eventId(), event.eventId());
          if (this == shift) {
            assertEquals(CUTOFF, proof.priorSeal().through());
            assertTrue(issued.contains(proof.priorSeal()));
            assertTrue(proof.priorSeal().producerHead().commitSeq() < origin.batch().commitSeq());
            assertEquals(CUTOFF, frame.closedThrough());
            assertEquals(4 + i, proof.sequence());
          } else assertNull(proof.priorSeal());
        } else {
          assertEquals(original.eventId(), event.eventId());
          assertEquals(original.value(), event.value());
        }
        consume(Decision.BUFFERED);
      }
      assertNotEquals(originals.get(0).eventId(), originals.get(1).eventId());
      var head = log.head();
      assertEquals(DerivedInbox.Progress.EMPTY, advance(at));
      assertEquals(head, log.head());
      assertTrue(inbox.input(target, position).isEmpty());
      if (late) {
        var first = inbox.evidence(position - 2);
        var second = inbox.evidence(position - 1);
        restart();
        assertEquals(Outcome.COMMITTED, producer.lookup(batch.reference()).outcome());
        assertEquals(batch, producer.committed(first.orElseThrow().origin().batch().commitSeq()));
        assertEquals(first, inbox.evidence(position - 2));
        assertEquals(second, inbox.evidence(position - 1));
        assertEquals(DerivedInbox.Progress.EMPTY, advance(at + 1));
        assertEquals(head, log.head());
        if (this == shift) {
          var left = first.orElseThrow();
          var right = second.orElseThrow();
          assertEquals(left.priorSeal(), right.priorSeal());
          System.out.println("FIRST_TAKEOVER producerBatch=" + left.origin().batch().commitSeq()
              + " messages=" + left.origin().message() + "/" + right.origin().message()
              + " shift=" + left.sequence() + "/" + right.sequence()
              + " cutoff=" + left.priorSeal().through() + " original=" + millis(left.original().eventTime())
              + " takeover=" + left.takenAtMillis() + " lookup=COMMITTED trigger=" + pair.get(0).trigger().value());
        }
      }
      return originals;
    }

    List<ObjectValue> rows(String kind) {
      return results.stream().filter(r -> kind.equals(r.recordKind())).map(OutputRecord::payload).toList();
    }

    @Override public void close() {
      host.close();
      log.close();
    }
  }

  /** 两份真实帧的序号相同，交换凭据不同。跨边替换整帧、拼接另一边的原文均应拒绝。 */
  void rejectMismatch() {
    long pos = 0;
    var frame = Frame.decode(shift.inbox.input(shift.target, pos).orElseThrow().source());
    var other = Frame.decode(day.inbox.input(day.target, pos).orElseThrow().source());
    assertNotEquals(frame.source(), other.source());
    assertThrows(SecurityException.class, () -> shift.requireAccess(day.edge.grant(), WRITER, shift.owner));
    assertEquals("DERIVED_TARGET_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> shift.inbox.input(day.target, pos)).getMessage());
    var altered = new Frame(frame.branchId(), frame.subject(), frame.action(), frame.takeoverSeq(),
        frame.recordedAtMillis(), other.source(), frame.readingJson(), frame.points(), frame.marker(),
        frame.closedThrough(), frame.sourceProgressMillis(), frame.positions());
    for (var bad : List.of(other, altered)) assertEquals("DERIVED_FRAME_CONFLICT",
        assertThrows(IllegalArgumentException.class, () -> shift.inbox.decode(bad)).getMessage());
  }

  @Override public void close() {
    day.close();
    shift.close();
    producer.close();
  }
}
