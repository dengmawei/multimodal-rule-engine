package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.AlarmDeliveryEvidence.*;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static io.gewu.platform.json.RuntimeIdentities.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.AlarmChannel.Start;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.*;

/** 每次从固定起点独立重放。只保留原批引用和交付责任，不以回调中的尝试号生成证明。 */
final class AlarmJournalPrefix {
  private record Event(String format, Boundary start, long sequence, long epoch,
                       String kind, String message, Identity exclusionProof) {}
  private record Obligation(Request request, Identity envelope, RuntimeDelivery original, Boundary before) {}

  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  private final Start start;
  private final PackageDigest binding;
  private final Boundary origin;
  private final List<Boundary> frames = new ArrayList<>();
  private final Deque<Obligation> pending = new ArrayDeque<>();
  private final Set<Identity> businesses = new HashSet<>();
  private final Set<Identity> envelopes = new HashSet<>();
  private final Request requested;
  private final Kind kind;
  private final Anchor required;
  private int scanned;
  private Boundary unresolved;
  private RuntimeDelivery reserved;
  private PackageDigest digest;
  private long sequence;
  private Anchor previous;
  private Proof found;

  AlarmJournalPrefix(Start start, Request requested, Kind kind, Anchor required) {
    this.start = start;
    this.binding = start.digest();
    this.origin = start.deliveryWriter().origin();
    this.digest = origin.frameDigest();
    this.requested = requested;
    this.kind = kind;
    this.required = required;
  }

  /** 先读计算分区。每个受管告警输入占一位，空输出也必须保留原始前驱和已提交引用。 */
  void compute(byte[] bytes) {
    var frame = codec.read(new String(bytes, UTF_8), RuntimeCommit.class);
    require(Arrays.equals(bytes, codec.write(frame).getBytes(UTF_8)), INVALID);
    var before = frames.isEmpty() ? origin : frames.get(frames.size() - 1);
    var writer = start.deliveryWriter();
    var owner = new Authority(before, writer.epoch(), writer.permit(), Map.of(new Identity("input"), before.commitSeq()),
        writer.format(), null);
    frame.requireAppend(owner);
    require(frame.inputs().size() == 1 && frame.inputs().get(0).nextPosition() == frame.commitSeq(), INVALID);
    start.requireTargets(frame);

    var ref = codec.reference(frame);
    frames.add(ref);
    for (var calculation : frame.calculations()) {
      for (var result : calculation.results()) {
        var target = result.targets().get(0);
        require(businesses.add(target.payloadRef()) && envelopes.add(result.resultKey()), INVALID);
        var output = outputId(ref.partition(), calculation.key(), result);
        var effect = effectId(output, target);
        var attempt = attemptId(effect, 1);
        var delivery = new RuntimeDelivery(RuntimeMessage.VERSION, ref, output, target, effect, 1, attempt, null);
        pending.addLast(new Obligation(new Request(envelopes.size(), ref, attempt), result.resultKey(), delivery, before));
      }
    }
  }

  /** 原事件按 Worker 规范字节串接。固定签发只容许首次 GRANT，不接纳跨代续写或无独立证明的排除。 */
  void delivery(byte[] bytes) {
    var event = WorkerPreparationCodec.read(bytes, Event.class);
    var raw = WorkerPreparationCodec.write(event);
    require(Arrays.equals(bytes, raw.getBytes(UTF_8)) && "worker-delivery-v1".equals(event.format())
        && origin.equals(event.start()) && event.sequence() == Math.incrementExact(sequence)
        && event.epoch() == start.deliveryWriter().deliveryEpoch() && event.exclusionProof() == null, INVALID);
    sequence = event.sequence();
    digest = PackageDigest.ofBytes((digest.value() + raw).getBytes(UTF_8));
    if (sequence == 1) {
      require("GRANT".equals(event.kind()) && event.message() == null, INVALID);
      return;
    }

    switch (event.kind()) {
      case "SCAN" -> scan(message(event, Lookup.class));
      case "RESERVE" -> action(event, Kind.RESERVE);
      case "CONFIRM" -> action(event, Kind.CONFIRM);
      default -> throw new IllegalArgumentException(INVALID);
    }
    if (required != null && sequence == required.sequence())
      require(unresolved == null && required.equals(anchor()), INVALID);
  }

  private <T extends RuntimeMessage> T message(Event event, Class<T> type) {
    var value = codec.read(event.message(), type);
    require(codec.write(value).equals(event.message()), INVALID);
    return value;
  }

  private void scan(Lookup lookup) {
    require(scanned < frames.size() && frames.get(scanned).equals(lookup.requested()), INVALID);
    if (unresolved == null) {
      require(lookup.outcome() == Outcome.UNKNOWN, INVALID);
      unresolved = lookup.requested();
    } else {
      require(unresolved.equals(lookup.requested()) && lookup.outcome() == Outcome.COMMITTED, INVALID);
      scanned++;
      unresolved = null;
    }
  }

  private Anchor anchor() {
    var head = scanned == 0 ? origin : frames.get(scanned - 1);
    var next = pending.peekFirst();
    // 后续计算帧可能已在 Kafka 中，但尚未被当时的交付 SCAN 纳入。
    var release = next == null || next.request().frame().commitSeq() > scanned ? head : next.before();
    return new Anchor(sequence, digest, head, null, release);
  }

  private void action(Event event, Kind actual) {
    var first = pending.peekFirst();
    require(unresolved == null && first != null && first.request().frame().commitSeq() <= scanned, INVALID);
    var delivery = message(event, RuntimeDelivery.class);
    if (actual == Kind.RESERVE) {
      require(reserved == null && first.original().equals(delivery), INVALID);
      reserved = delivery;
    } else {
      require(reserved != null && delivery.confirmation() != null && reserved.reconcile(delivery).equals(delivery),
          INVALID);
      reserved = null;
      pending.removeFirst();
    }

    var current = anchor();
    if (kind == actual && requested.equals(first.request())) {
      require(found == null, INVALID);
      found = new Proof(actual, binding, event.epoch(), Journal.of(start), first.request(), first.envelope(),
          delivery, previous, current);
    }
    previous = current;
  }

  List<Boundary> frames() { return List.copyOf(frames); }

  Anchor finish(Boundary controlHead) {
    require(!frames.isEmpty() && scanned == frames.size() && unresolved == null
        && frames.get(scanned - 1).equals(controlHead) && (required == null || sequence >= required.sequence()), INVALID);
    return anchor();
  }

  Proof proof() {
    require(found != null, INVALID);
    return found;
  }
}
