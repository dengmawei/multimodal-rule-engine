package io.gewu.platform.json;

import static io.gewu.platform.json.RuntimeIdentities.*;
import static io.gewu.platform.json.RuntimeVectors.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeWindow.Domain;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class RuntimeCommitVectorTest {
  private final RuntimeCommit frame;
  private final Lookup pending;
  private final Lookup proof;
  private final Boundary original;

  RuntimeCommitVectorTest() throws IOException {
    frame = roundTrip(vector("commit"), RuntimeCommit.class);
    pending = roundTrip(vector("lookup"), Lookup.class);
    original = WIRE.reference(frame);
    proof = new Lookup(2, original, Outcome.COMMITTED);
  }

  @Test void unknownBatchFencesRetriesEvenAfterTransferOfOwnership() throws IOException {
    var transfer = vector("handover");
    var head = frame.predecessor();
    var format = frame.stateFormat();
    long previousEpoch = Long.parseLong(transfer.get("previousEpoch").stringValue());
    long currentEpoch = Long.parseLong(transfer.get("currentEpoch").stringValue());
    var previousPermit = new Identity(transfer.get("previousPermit").stringValue());
    var currentPermit = new Identity(transfer.get("currentPermit").stringValue());
    var positions = Map.of(new Identity("progress"),
        Long.parseLong(transfer.at("/nextPositions/progress").stringValue()));
    var current = new Authority(head, currentEpoch, currentPermit, positions, format, null);
    assertEquals(original, pending.requested());
    assertEquals(frame.stateDigest(), digest(transfer.get("stateBytes").stringValue()));
    assertEquals(Decision.QUERY_ORIGINAL, pending.decide(original));
    assertEquals(Decision.RECHECK_FOR_RETRY, new Lookup(2, original, Outcome.NOT_COMMITTED).decide(original));
    assertEquals(Decision.RESTORE_COMMITTED, proof.decide(original));
    assertThrows(IllegalArgumentException.class, () -> proof.decide(head));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(
        new Authority(head, currentEpoch, currentPermit, positions, format, original)));
    assertThrows(IllegalStateException.class, () -> WIRE.transfer(frame, pending, 0));
    assertDoesNotThrow(() -> frame.requireAppend(current));

    var stale = new RuntimeCommit(2, head, previousEpoch, previousPermit, frame.commitSeq(), frame.inputs(),
        format, frame.stateDigest(), frame.pendingActions(), frame.calculations(), frame.handoffs());
    assertThrows(IllegalStateException.class, () -> stale.requireAppend(current));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(
        new Authority(head, currentEpoch, null, positions, format, null)));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(
        new Authority(original, currentEpoch, currentPermit, positions, format, null)));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(
        new Authority(head, currentEpoch, currentPermit, Map.of(new Identity("progress"), 16L), format, null)));
    var changed = new CodecRef(format.packageDigest(), format.declaration(), digest("different-schema"));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(
        new Authority(head, currentEpoch, currentPermit, positions, changed, null)));

    // 同一候选换许可后整帧引用不同，业务身份不变。旧证明不得用于新候选。
    var previous = WIRE.reference(stale);
    assertThrows(IllegalStateException.class, () -> WIRE.retry(frame, pending, current));
    assertThrows(IllegalStateException.class, () -> WIRE.retry(frame, proof, current));
    assertThrows(IllegalArgumentException.class, () -> WIRE.retry(stale, pending, current));
    var excluded = new Lookup(2, previous, Outcome.NOT_COMMITTED);
    assertEquals(frame, WIRE.retry(stale, excluded, current));
    assertNotEquals(original.frameDigest(), previous.frameDigest());
    assertThrows(IllegalArgumentException.class, () -> proof.decide(previous));
    assertEquals(output(frame), output(stale));
    var target = frame.calculations().get(0).results().get(0).targets().get(0);
    assertEquals(effectId(output(frame), target), effectId(output(stale), target));
  }

  private static Identity output(RuntimeCommit commit) {
    var work = commit.calculations().get(0);
    return outputId(commit.predecessor().partition(), work.key(), work.results().get(0));
  }

  @Test void stageReplayRetainsOriginalKeyAndFullUpstreamBoundary() throws IOException {
    var route = roundTrip(vector("transfer"), Transfer.class);
    var replay = WIRE.transfer(frame, proof, 0);
    route.requireReplay(replay);
    assertEquals(original, route.upstream());
    assertEquals(new Identity("unit"), route.originalKey().domain());
    assertEquals(new Identity("U01"), route.originalKey().value());
    assertEquals(new Identity("site"), route.route().destinationKey().domain());
    assertEquals(new Identity("p4"), route.route().destinationPartition());
    assertThrows(IllegalArgumentException.class, () -> route.requireReplay(
        new Transfer(2, original, 1, route.originalKey(), route.triggerId(), route.route())));
    var action = new Action(new Identity("mean"), route.originalKey(), new Identity("close-10000"),
        Domain.EVENT_TIME, 10000, 1);
    assertEquals(actionId(original.partition(), action), route.triggerId());
    assertEquals(List.of(Domain.EVENT_TIME, Domain.RUNTIME_CLOCK),
        frame.pendingActions().stream().map(Action::domain).toList());
  }

  @Test void confirmedCalculationAndUnknownTargetCoexistAndQueryDoesNotResend() throws IOException {
    var targets = vector("targets");
    var a = roundTrip(targets.get("confirmedA"), RuntimeDelivery.class);
    var b = roundTrip(targets.get("unknownB"), RuntimeDelivery.class);
    var answer = roundTrip(targets.get("queriedB"), RuntimeDelivery.class);
    var payload = vector("handover").get("payload").stringValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for (var attempt : List.of(a, b, answer)) {
      WIRE.requireDelivery(frame, proof, attempt);
      assertEquals(output(frame), attempt.outputId());
      attempt.target().requirePayload(payload);
      assertThrows(IllegalArgumentException.class, () -> attempt.target().requirePayload(new byte[0]));
    }
    assertEquals(RuntimeDelivery.Status.ACKNOWLEDGED, a.status());
    assertEquals(RuntimeDelivery.Status.UNKNOWN, b.status());
    assertNotEquals(a.effectId(), b.effectId());
    assertThrows(IllegalArgumentException.class, () -> b.reconcile(a));
    assertThrows(IllegalStateException.class, () -> WIRE.requireDelivery(frame, pending, b));
    var settled = b.reconcile(answer);
    assertEquals(answer, settled.reconcile(answer));
    assertEquals(RuntimeDelivery.Status.ACKNOWLEDGED, settled.status());
    assertEquals(13000L, a.confirmation().confirmedAtMillis());
    assertEquals(14000L, settled.confirmation().confirmedAtMillis());
    assertEquals(1, settled.attemptNo());
    assertEquals(b.attemptId(), settled.attemptId());
    assertNotEquals(b.attemptId(), attemptId(b.effectId(), 2));
    assertEquals(original, WIRE.reference(frame));

    var revised = new Target(b.target().targetId(), new Revision("4"),
        b.target().payloadRef(), b.target().payloadDigest());
    assertNotEquals(b.effectId(), effectId(output(frame), revised));
    var work = frame.calculations().get(0);
    var result = work.results().get(0);
    var correction = new Result(result.nodeId(), result.portId(), result.resultKey(), new Revision("2"),
        result.effectiveAtMillis(), result.finalizedAtMillis(), result.targets());
    assertNotEquals(output(frame), outputId(original.partition(), work.key(), correction));
    assertThrows(IllegalArgumentException.class, () -> new Result(result.nodeId(), result.portId(),
        result.resultKey(), result.revision(), 10000, 13000L, List.of(b.target(), b.target())));
  }

  @Test void changingProofMaterialIsDetectedEvenWhenEffectIdIsUnchanged() throws IOException {
    var unknown = vector("targets").get("unknownB").toString();
    var tampered = WIRE.read(unknown.replace("payload-28", "other"), RuntimeDelivery.class);
    assertThrows(IllegalArgumentException.class, () -> WIRE.requireDelivery(frame, proof, tampered));
    assertThrows(WireException.class, () ->
        WIRE.read(unknown.replace("\"attemptNo\":\"1\"", "\"attemptNo\":\"2\""), RuntimeDelivery.class));
    var encoded = WIRE.write(frame);
    var altered = WIRE.read(encoded.replace("close-20000", "close-30000"), RuntimeCommit.class);
    assertThrows(IllegalArgumentException.class, () -> proof.decide(WIRE.reference(altered)));
    for (String invalid : List.of(
        encoded.replace("\"ownerEpoch\":\"8\"", "\"ownerEpoch\":8"),
        encoded.replace("\"commitSeq\":\"42\"", "\"commitSeq\":\"44\""),
        encoded.replace("\"position\":\"17\"", "\"position\":\"017\""),
        encoded.replace("RUNTIME_CLOCK", "WALL"),
        encoded.replace("\"targets\":", "\"unknown\":true,\"targets\":"),
        encoded.replace("\"inputs\":", "\"inputs\":[],\"inputs\":"),
        encoded.replace("\"inputs\":", "\"extra\":null,\"inputs\":"),
        encoded + encoded)) {
      assertNotEquals(encoded, invalid);
      assertThrows(WireException.class, () -> WIRE.read(invalid, RuntimeCommit.class));
    }
    var unsupported = encoded.replace("\"formatVersion\":2", "\"formatVersion\":99");
    var failure = assertThrows(WireException.class, () -> WIRE.read(unsupported, RuntimeCommit.class));
    assertEquals("UNSUPPORTED_VERSION", failure.diagnostic().code());
  }

  @Test void timerOnlyBatchHasNoFakeInputAndCannotRepeatAResultOrSlot() {
    var timer = new RuntimeCommit(2, frame.predecessor(), 8, frame.permitId(), 42, List.of(),
        frame.stateFormat(), frame.stateDigest(), frame.pendingActions(), frame.calculations(), frame.handoffs());
    assertEquals(timer, WIRE.read(WIRE.write(timer), RuntimeCommit.class));
    timer.requireAppend(new Authority(frame.predecessor(), 8, frame.permitId(), Map.of(), frame.stateFormat(), null));
    var work = frame.calculations().get(0);
    var repeated = new Calculation(work.key(), null, new Identity("other"), work.results());
    assertThrows(IllegalArgumentException.class, () -> new RuntimeCommit(2, timer.predecessor(), 8, timer.permitId(),
        42, List.of(), timer.stateFormat(), timer.stateDigest(), List.of(), List.of(work, repeated), List.of()));
    var slot = timer.pendingActions().get(0);
    assertThrows(IllegalArgumentException.class, () -> new RuntimeCommit(2, timer.predecessor(), 8, timer.permitId(),
        42, List.of(), timer.stateFormat(), timer.stateDigest(), List.of(slot, slot), List.of(), List.of()));
  }
}
