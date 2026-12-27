package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.ingress.ManagedTimeSamples.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.OperatorPlanAdmission.Compiled;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** 精确包探针共享的严格边。内存存储，真实来源、接管和查证，按上游已确认快照的实际进度封口。 */
final class CommittedRoute implements AutoCloseable, DerivedInbox.Authority {
  private final ManagedExchange edge;
  private final Permit writer, owner;
  private final PartitionJournal source;
  private final InMemoryJournal storage = new InMemoryJournal();
  private final Map<Boundary, DerivedInbox.Seal> proofs = new HashMap<>();
  private final AtomicReference<PartitionBatch> retained = new AtomicReference<>();
  private PartitionJournal log;
  private DerivedInbox inbox;
  private long through = Long.MIN_VALUE;
  private long position;
  private int epoch;

  CommittedRoute(Compiled plan, ResolvedNode from, ResolvedNode to, Route route) {
    var spec = plan.graph().exchanges().stream().filter(s -> s.edge().from().nodeId().equals(from.nodeId())
        && s.edge().to().nodeId().equals(to.nodeId())).findFirst().orElseThrow();
    var grant = new ManagedExchange.Grant(plan.fingerprint(), spec.exchangeId(), part(spec.fromStage()),
        part(spec.toStage()), from.packageDigest(), from.configFingerprint(), route.branch(),
        ManagedExchange.Publication.ORIGINAL);
    edge = new ManagedExchange(plan, grant);
    var wrong = plan.graph().exchanges().stream().filter(s -> !spec.equals(s)).findFirst().orElseThrow();
    assertEquals("DERIVED_GRANT_MISMATCH", assertThrows(IllegalArgumentException.class, () ->
        new ManagedExchange(plan, new ManagedExchange.Grant(plan.fingerprint(), wrong.exchangeId(), grant.producer(),
            grant.consumer(), grant.archive(), grant.config(), grant.branch(), grant.publication()))).getMessage());
    writer = new Permit(grant.producer(), 1, id("producer"));
    owner = new Permit(part(id("inbox-" + spec.exchangeId().value())), 1, id("receipt"));
    source = new InMemoryJournal().open(edge.producerStart(), VERSION, writer);
    reopen();
    System.out.println("edge=" + spec.exchangeId().value() + " admission=" + plan.fingerprint().value()
        + " ORIGINAL wrong edge=DERIVED_GRANT_MISMATCH");
  }

  private static Partition part(Identity stage) {
    return new Partition(TARGET.spaceId(), TARGET.runScope(), TARGET.version(), stage, TARGET.partitionId());
  }

  static RuntimeCommit.Partition partition(ResolvedNode node) {
    return new RuntimeCommit.Partition(TARGET.spaceId(), TARGET.runScope(), TARGET.version(),
        node.nodeId(), TARGET.partitionId());
  }

  @Override public void requireAccess(ManagedExchange.Grant grant, Permit producer, Permit receiver) {
    assertEquals(edge.grant(), grant);
    assertEquals(writer, producer);
    assertEquals(owner.partition(), receiver.partition());
    assertEquals(epoch, receiver.ownerEpoch());
  }

  @Override public void requireSeal(ManagedExchange.Grant grant, DerivedInbox.Seal seal) {
    assertEquals(edge.grant(), grant);
    assertEquals(proofs.get(seal.producerHead()), seal);
  }

  void reopen() {
    if (log != null) log.close();
    var current = new Permit(owner.partition(), ++epoch, id("receipt-" + epoch));
    log = storage.open(edge.inboxStart(owner.partition()), DerivedInbox.VERSION, current);
    inbox = new DerivedInbox(edge, new StageInbox.Upstream(writer, source), current, log, this,
        Optional.ofNullable(retained.get()), retained::set);
    if (retained.get() != null) {
      assertEquals(Outcome.COMMITTED, log.lookup(retained.get().reference()).outcome());
      System.out.println("restored=" + edge.grant().exchange().value() + " epoch=" + epoch
          + " head=" + log.head().commitSeq() + " cursor=" + position + " lookup=COMMITTED");
    }
  }

  void commit(Event event, Result result) {
    var messages = new ArrayList<PartitionBatch.StageInput>();
    for (var output : result.outputs()) messages.add(edge.send(output, messages.size()));
    var step = new PartitionBatch.Step(event.position(), event.kind(), event.trigger(), event.source(),
        List.of(), List.of(), messages, List.of());
    var batch = new PartitionBatch(writer, source.head(), id("attempt-" + event.position()), VERSION, List.of(step));
    var at = BranchTimeline.Frame.decode(event.source()).recordedAtMillis();
    assertEquals(DerivedInbox.Progress.EMPTY, inbox.advance(at, retained::set));
    assertEquals(Outcome.COMMITTED, source.submit(batch).outcome());
    if (messages.isEmpty()) {
      assertEquals(DerivedInbox.Progress.SCANNED, inbox.advance(at, retained::set));
    } else {
      for (var output : result.outputs()) {
        long index = log.head().nextPosition();
        assertEquals(DerivedInbox.Progress.RECORDED, inbox.advance(at, retained::set));
        var proof = inbox.evidence(index).orElseThrow();
        assertEquals(batch.reference().result(), proof.origin().batch());
        assertEquals(output.value(), proof.original().value());
        var input = inbox.decode(BranchTimeline.Frame.decode(
            inbox.input(edge.grant().consumer(), index).orElseThrow().source())).get(0).event();
        assertEquals(proof.original().eventId(), input.eventId());
        assertEquals(output.value(), input.value());
        assertEquals(Map.of("sourceNodeId", output.owner().nodeId(), "sourcePortId", id(output.port())), input.trace());
        System.out.println("producer=" + output.owner().nodeId().value() + " batch=" + source.head().commitSeq()
            + " digest=" + source.head().frameDigest().value() + " receipt=" + proof.sequence()
            + " event=" + input.eventId().value() + " trace=" + new TreeMap<>(input.trace()));
      }
    }
    var closed = result.state().branches().values().iterator().next().closedThrough();
    if (closed != null && closed > through) {
      through = closed;
      var seal = new DerivedInbox.Seal(source.head(), through, source.head().frameDigest());
      proofs.put(source.head(), seal);
      inbox.seal(seal, at, retained::set);
    }
  }

  DerivedInbox decoder() { return inbox; }
  boolean hasNext() { return position < log.head().nextPosition(); }
  Event next() { return inbox.input(edge.grant().consumer(), position++).orElseThrow(); }

  @Override public void close() {
    log.close();
    source.close();
  }
}
