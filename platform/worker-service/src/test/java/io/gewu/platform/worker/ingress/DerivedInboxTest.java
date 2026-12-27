package io.gewu.platform.worker.ingress;

import static io.gewu.platform.contracts.RuntimeWindow.Policy.*;
import static io.gewu.platform.worker.host.ManagedExchange.Publication.*;
import static io.gewu.platform.worker.host.ManagedTimeHost.Mode.ORDERED;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 使用真实的受管回调和日志判定。受控准入、截止证明和内存持久层只验证交接语义。 */
class DerivedInboxTest extends ManagedTimeSamples {
  private static final long ORIGINAL_TIME = 28_800_001, CUTOFF = 29_100_000, TAKEN = 29_160_000;
  private static final Partition FROM = part("producer"), INBOX = part("inbox");
  private static final Permit WRITER = new Permit(FROM, 1, id("writer"));
  private static final Permit OWNER = new Permit(INBOX, 1, id("owner"));
  private static final Identity EDGE = id("exchange");
  private static final Binding LEFT_NODE = binding(LEFT, ManagedProfile.Clocks.EVENT_TIME, false,
      (context, state, input, timer, output) -> {
        output.emit("out", input);
        output.emit("out", value(input.entityKey(), ORIGINAL_TIME, 7));
      });
  private static final Binding RIGHT_NODE = binding(RIGHT, ManagedProfile.Clocks.RUNTIME_CLOCK, false,
      (context, state, input, timer, out) -> out.emit("out", input));
  private static final Route LIVE = route(A, A, ORDERED, TIMELY, RIGHT);
  private static final Route FULL = route(A, A, ORDERED, STRICT, RIGHT);
  private final InMemoryJournal storage = new InMemoryJournal();
  private final AtomicReference<PartitionBatch> retained = new AtomicReference<>();
  private final DerivedInbox.Authority authority = new DerivedInbox.Authority() {
    @Override public void requireAccess(ManagedExchange.Grant grant, Permit producer, Permit inbox) {
      if (!WRITER.equals(producer) || !INBOX.equals(inbox.partition())) throw new SecurityException();
    }
    @Override public void requireSeal(ManagedExchange.Grant grant, DerivedInbox.Seal seal) {
      if (!DIGEST.equals(seal.proof())) throw new SecurityException("UNTRUSTED_CUTOFF");
    }
  };

  private static Partition part(String stage) {
    return new Partition(TARGET.spaceId(), TARGET.runScope(), TARGET.version(), id(stage), TARGET.partitionId());
  }

  private static OperatorPlanAdmission.Compiled plan() {
    var nodes = new ArrayList<NodeSpec>();
    var stages = new ArrayList<StageSpec>();
    var layouts = new ArrayList<PartitionPlanner.Stage>();
    var edge = new EdgeSpec(EDGE, new PortRef(LEFT, id("out")), new PortRef(RIGHT, id("in")),
        LEFT_NODE.node().outputContracts().get("out"));
    for (var b : List.of(LEFT_NODE, RIGHT_NODE)) {
      var stage = b == LEFT_NODE ? FROM.stageId() : TARGET.stageId();
      var node = b.node();
      var demands = node.requirements();
      nodes.add(new NodeSpec(node, new Revision("1"), id("validation"), Role.OPERATOR, null, DIGEST));
      stages.add(new StageSpec(stage, List.of(node.nodeId()), Role.OPERATOR, demands,
          b == LEFT_NODE ? List.of() : List.of(new PortMapping(id("in"), edge.to(), EDGE)),
          b == LEFT_NODE ? List.of(new PortMapping(id("out"), edge.from(), EDGE)) : List.of(), List.of()));
      var caps = node.requiredCapabilities().stream().map(Identity::new).toList();
      layouts.add(new PartitionPlanner.Stage(stage, demands.partition(), demands.orderingProfile(), caps,
          List.of(new PartitionPlanner.Budget(1024, 64, caps)), null,
          List.of(new PartitionPlanner.Member(A, 64, 64, null))));
    }
    var demand = RIGHT_NODE.node().requirements();
    var exchange = new ExchangeSpec(EDGE, edge, FROM.stageId(), TARGET.stageId(), id("out"), id("in"),
        ExecutionPlan.Mode.FORWARD, demand.partition(), demand.orderingProfile());
    var graph = new ExecutionPlan(id("rules"), DIGEST, DIGEST, DIGEST, nodes, stages, List.of(exchange), List.of());
    var request = new PartitionPlanner.Request(DIGEST, null, 1, 1, layouts,
        List.of(new PartitionPlanner.Exchange(EDGE, FROM.stageId(), TARGET.stageId(), null, List.of())));
    var partitions = LogicalPartitionPlan.freeze(request, PartitionPlanner.Strategy.STABLE);
    return new OperatorPlanAdmission.Compiled(TARGET.spaceId(), graph, partitions, DIGEST, List.of());
  }

  private static ManagedExchange edge(Route route, ManagedExchange.Publication publication) {
    return new ManagedExchange(plan(), new ManagedExchange.Grant(DIGEST, EDGE, FROM, TARGET,
        DIGEST, DIGEST, route.branch(), publication));
  }

  private static List<Emission> emit() {
    var id = new RuntimeCommit.Partition(FROM.spaceId(), FROM.runScope(), FROM.version(), FROM.stageId(), FROM.partitionId());
    var route = route(A, A, ORDERED, STRICT, LEFT);
    try (var source = new Source(route);
         var producer = new ManagedTimeHost(id, LIMITS, AVAILABLE, List.of(LEFT_NODE), List.of(route))) {
      var pending = producer.apply(producer.empty(), source.sample(A, ORIGINAL_TIME, ORIGINAL_TIME, 6));
      return producer.apply(pending.state(), source.progress(ORIGINAL_TIME + 1)).outputs();
    }
  }

  private static PartitionBatch original(ManagedExchange edge, List<StageInput> messages) {
    var trigger = new Trigger(id("device"), 0, 8, id("first"), A);
    var step = new Step(0, Kind.INPUT, trigger, "AQ==", List.of(), List.of(), messages, List.of());
    return new PartitionBatch(WRITER, edge.producerStart(), id("attempt"), VERSION, List.of(step));
  }

  private DerivedInbox inbox(ManagedExchange edge, PartitionJournal from, PartitionJournal log, Permit owner) {
    return new DerivedInbox(edge, new StageInbox.Upstream(WRITER, from), owner, log, authority,
        Optional.ofNullable(retained.get()), retained::set);
  }

  private static ManagedTimeHost host(DerivedInbox inbox) {
    var node = new Binding(RIGHT_NODE.node(), RIGHT_NODE.factory(), Map.of(), RIGHT_NODE.inputs(),
        inbox, RIGHT_NODE.phase(), RIGHT_NODE.diagnose());
    return host(node, LIVE);
  }

  @Test void latePairKeepsOriginalAndPriorCutoffAcrossLostReceiptAndRestart() {
    var edge = edge(LIVE, FIRST_TAKEOVER);
    var start = edge.inboxStart(INBOX);
    var events = emit();
    var next = new Permit(INBOX, 2, id("next"));
    try (var from = new InMemoryJournal().open(edge.producerStart(), VERSION, WRITER)) {
      try (var log = storage.open(start, DerivedInbox.VERSION, OWNER)) {
        var inbox = inbox(edge, from, log, OWNER);
        assertThrows(SecurityException.class, () -> inbox.seal(new DerivedInbox.Seal(from.head(), CUTOFF,
            PackageDigest.ofBytes(new byte[]{1})), CUTOFF, retained::set));
        inbox.seal(new DerivedInbox.Seal(from.head(), CUTOFF, DIGEST), CUTOFF, retained::set);
        assertEquals(DerivedInbox.Progress.EMPTY, inbox.advance(TAKEN, retained::set));
        var batch = original(edge, List.of(edge.send(events.get(0), 0), edge.send(events.get(1), 1)));
        assertEquals(Outcome.COMMITTED, from.submit(batch).outcome());
        storage.after = b -> { throw new IllegalStateException("AFTER_APPEND"); };
        assertThrows(PartitionJournal.Uncertain.class, () -> inbox.advance(TAKEN, retained::set));
        assertThrows(IllegalStateException.class, () -> inbox.advance(TAKEN + 1, retained::set));
      }
      storage.after = b -> {};
      try (var log = storage.open(start, DerivedInbox.VERSION, next)) {
        var inbox = inbox(edge, from, log, next);
        assertEquals(DerivedInbox.Progress.RECORDED, inbox.advance(TAKEN, retained::set));
        assertEquals(DerivedInbox.Progress.EMPTY, inbox.advance(TAKEN + 9000, retained::set));
        assertEquals(3, log.head().commitSeq());
        var proof = inbox.evidence(1).orElseThrow();
        assertEquals(2, proof.sequence());
        assertEquals(TAKEN, proof.takenAtMillis());
        assertEquals(CUTOFF, proof.priorSeal().through());
        assertEquals(ORIGINAL_TIME, proof.original().eventTime().instant().toEpochMilli());
        assertEquals(from.head(), proof.origin().batch());
        var frame = Frame.decode(inbox.input(TARGET, 1).orElseThrow().source());
        var event = inbox.decode(frame).get(0).event();
        assertEquals(proof.original().eventId(), event.trace().get("original"));
        assertNotEquals(event.eventId(), proof.original().eventId());
        assertEquals(proof.original().payload(), event.payload());
        assertEquals(TAKEN, event.eventTime().instant().toEpochMilli());

        inbox.seal(new DerivedInbox.Seal(from.head(), TAKEN + 1, DIGEST), TAKEN + 1, retained::set);
        try (var host = host(inbox)) {
          var state = host.apply(host.empty(), inbox.input(TARGET, 0).orElseThrow()).state();
          for (int i = 1; i <= 2; i++) {
            var buffered = host.apply(state, inbox.input(TARGET, i).orElseThrow());
            assertEquals(Decision.BUFFERED, buffered.decision());
            assertEquals(CUTOFF, buffered.state().branches().get(A).closedThrough());
            state = buffered.state();
          }
          var result = host.apply(state, inbox.input(TARGET, 3).orElseThrow());
          assertEquals(List.of(6, 7), result.outputs().stream().map(e -> number(e.value())).toList());
          assertThrows(IllegalArgumentException.class, () -> host.apply(result.state(), inbox.input(TARGET, 1).orElseThrow()));
        }
        System.out.println("original=28800001 cutoff=29100000 takeover=29160000 lookup=COMMITTED sequence=2,3 output=[6,7]");
      }
    }
  }

  @Test void ordinaryLateInputAndOriginalPublicationStayLate() {
    var edge = edge(LIVE, ORIGINAL);
    try (var from = new InMemoryJournal().open(edge.producerStart(), VERSION, WRITER);
         var log = storage.open(edge.inboxStart(INBOX), DerivedInbox.VERSION, OWNER)) {
      var inbox = inbox(edge, from, log, OWNER);
      inbox.seal(new DerivedInbox.Seal(from.head(), CUTOFF, DIGEST), CUTOFF, retained::set);
      from.submit(original(edge, List.of(edge.send(emit().get(0), 0))));
      inbox.advance(TAKEN, retained::set);
      try (var host = host(inbox)) {
        var state = host.apply(host.empty(), inbox.input(TARGET, 0).orElseThrow()).state();
        assertEquals(Decision.LATE, host.apply(state, inbox.input(TARGET, 1).orElseThrow()).decision());
      }
      try (var raw = new Source(LIVE); var host = host(RIGHT_NODE, LIVE)) {
        var state = host.apply(host.empty(), raw.cutoff(A, CUTOFF)).state();
        var late = raw.sample(A, TAKEN, ORIGINAL_TIME, 6);
        assertEquals(Decision.LATE, host.apply(state, late).decision());
        assertThrows(IllegalArgumentException.class, () -> inbox.decode(Frame.decode(late.source())));
      }
    }
    assertThrows(IllegalArgumentException.class, () -> edge(FULL, FIRST_TAKEOVER));
  }

  @Test void provenAbsentRetryUsesRetainedFirstTimeAndPosition() {
    var edge = edge(LIVE, FIRST_TAKEOVER);
    var base = edge.inboxStart(INBOX);
    try (var from = new InMemoryJournal().open(edge.producerStart(), VERSION, WRITER)) {
      from.submit(original(edge, List.of(edge.send(emit().get(0), 0))));
      try (var log = storage.open(base, DerivedInbox.VERSION, OWNER)) {
        var inbox = inbox(edge, from, log, OWNER);
        storage.before = batch -> { throw new IllegalStateException("BEFORE_APPEND"); };
        assertThrows(PartitionJournal.Uncertain.class, () -> inbox.advance(TAKEN, retained::set));
      }
      var old = retained.get();
      storage.before = b -> {};
      var next = new Permit(INBOX, 2, id("next"));
      try (var log = storage.open(base, DerivedInbox.VERSION, next)) {
        assertEquals(Outcome.NOT_COMMITTED, log.lookup(old.reference()).outcome());
        var inbox = inbox(edge, from, log, next);
        assertEquals(old.steps(), log.committed(1).steps());
        assertEquals(TAKEN, inbox.evidence(0).orElseThrow().takenAtMillis());
        assertEquals(DerivedInbox.Progress.EMPTY, inbox.advance(TAKEN + 1234, retained::set));
      }
    }
  }

  @Test void ordinaryDecoderCannotImpersonateVerifiedProducer() {
    var rawBinding = new Binding(RIGHT_NODE.node(), RIGHT_NODE.factory(), Map.of(), RIGHT_NODE.inputs(), frame -> {
      var row = decode(frame).get(0).event();
      return List.of(new InputEvent("in", new EventRecord(row.eventId(), row.value(),
          Map.of("sourceNodeId", LEFT, "sourcePortId", id("out")))));
    }, RIGHT_NODE.phase(), RIGHT_NODE.diagnose());
    try (var source = new Source(LIVE); var host = host(rawBinding, LIVE)) {
      var state = host.apply(host.empty(), source.sample(A, 1, 1, 6)).state();
      var failure = assertThrows(IllegalArgumentException.class, () -> host.apply(state, source.cutoff(A, 2)));
      assertEquals("MANAGED_UNTRUSTED_SOURCE", failure.getMessage());
    }
  }

  @Test void trustedProducerOnlyAndNoTracePassthrough() {
    var edge = edge(FULL, ORIGINAL);
    var event = emit().get(0);
    assertThrows(IllegalArgumentException.class, () -> edge.send(new Emission(event.owner(), event.trigger(),
        "other", event.value()), 0));
    var wrong = new ManagedFrame.Owner(TARGET.spaceId(), TARGET.runScope(), FROM.stageId(), RIGHT, event.owner().key());
    assertThrows(IllegalArgumentException.class, () -> edge.send(new Emission(wrong, event.trigger(), "out", event.value()), 0));
    var other = PackageDigest.ofBytes(new byte[]{3});
    assertThrows(IllegalArgumentException.class, () -> new ManagedExchange(plan(), new ManagedExchange.Grant(
        DIGEST, EDGE, FROM, TARGET, other, DIGEST, FULL.branch(), ORIGINAL)));
    try (var from = new InMemoryJournal().open(edge.producerStart(), VERSION, WRITER);
         var log = storage.open(edge.inboxStart(INBOX), DerivedInbox.VERSION, OWNER)) {
      var inbox = inbox(edge, from, log, OWNER);
      var message = edge.send(event, 0);
      from.submit(original(edge, List.of(message)));
      inbox.advance(TAKEN, retained::set);
      var frame = Frame.decode(inbox.input(TARGET, 0).orElseThrow().source());
      var actual = inbox.decode(frame).get(0).event();
      assertEquals(Map.of("sourceNodeId", LEFT, "sourcePortId", id("out")), actual.trace());
      assertEquals(event.value(), actual.value());
      assertEquals(new TextValue(A.value()), actual.entityKey());

      var codec = new EventRecordJsonCodec();
      // 使用尚未接管的第二个合法消息号，确保检查命中原件内容，而非先被重号检查拦下。
      var second = edge.send(emit().get(1), 1);
      var bytes = PartitionUpdate.decode(second.payload());
      var mapper = new tools.jackson.databind.json.JsonMapper();
      var body = (tools.jackson.databind.node.ObjectNode) mapper.readTree(bytes);
      var valid = codec.decode(body.get("original").asString());
      var forged = new EventRecord(valid.eventId(), valid.value(), Map.of("sourceNodeId", RIGHT));
      body.put("original", codec.encode(forged));
      var altered = new StageInput(second.stage(), second.partition(), second.messageId(),
          PartitionUpdate.encode(mapper.writeValueAsBytes(body)));
      var step = new Step(1, Kind.INPUT, new Trigger(A, 0, 9, id("other"), A), "Ag==",
          List.of(), List.of(), List.of(altered), List.of());
      from.submit(new PartitionBatch(WRITER, from.head(), id("second"), VERSION, List.of(step)));
      assertEquals("DERIVED_OUTPUT_CONFLICT", assertThrows(IllegalArgumentException.class,
          () -> inbox.advance(TAKEN + 1, retained::set)).getMessage());
      assertEquals(1, log.head().commitSeq());
      System.out.println("trusted trace=" + actual.trace() + " wrong owner/port/archive/forged trace rejected");
    }
  }
}
