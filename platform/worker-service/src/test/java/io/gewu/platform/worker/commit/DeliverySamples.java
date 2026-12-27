package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 直接消费上游固定向量。原帧读取、权威提交证明和目标证据由受控样本提供。 */
class DeliverySamples implements DeliveryJournal.Access {
  static final Path VECTORS = Path.of("../contract-json/src/test/resources/runtime/v2").toAbsolutePath();
  final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  final RuntimeCommit frame;
  final Boundary start;
  final Boundary original;
  final RuntimeDelivery a;
  final RuntimeDelivery b;
  final RuntimeDelivery queried;
  final byte[] payload;
  final Map<Boundary, RuntimeCommit> frames = new HashMap<>();
  final List<Boundary> queries = new ArrayList<>();
  Outcome answer = Outcome.COMMITTED;

  DeliverySamples(Path vectors) throws IOException {
    frame = codec.read(Files.readString(vectors.resolve("commit.json")), RuntimeCommit.class);
    start = frame.predecessor();
    original = codec.read(Files.readString(vectors.resolve("lookup.json")), Lookup.class).requested();
    frames.put(codec.reference(frame), frame);
    var json = JsonMapper.builder().build();
    var attempts = json.readTree(Files.readString(vectors.resolve("targets.json")));
    a = codec.read(attempts.get("confirmedA").toString(), RuntimeDelivery.class);
    b = codec.read(attempts.get("unknownB").toString(), RuntimeDelivery.class);
    queried = codec.read(attempts.get("queriedB").toString(), RuntimeDelivery.class);
    payload = json.readTree(Files.readString(vectors.resolve("handover.json")))
        .get("payload").stringValue().getBytes(UTF_8);
  }

  @Override public void requireWriter(long epoch) {}
  @Override public Lookup lookup(Boundary ref) {
    queries.add(ref);
    return new Lookup(2, ref, answer);
  }
  @Override public RuntimeCommit committed(Boundary ref) {
    return Objects.requireNonNull(frames.get(ref), "MISSING_FRAME");
  }

  Boundary add(Boundary previous, Calculation... calculations) {
    var next = new RuntimeCommit(2, previous, frame.ownerEpoch(), frame.permitId(), previous.commitSeq() + 1,
        List.of(), frame.stateFormat(), frame.stateDigest(), List.of(), List.of(calculations), List.of());
    var ref = codec.reference(next);
    frames.put(ref, next);
    return ref;
  }

  Calculation calculation(String key, String result, Target... targets) {
    var source = frame.calculations().get(0).results().get(0);
    return new Calculation(new BusinessKey(new Identity("unit"), new Identity(key)), null,
        new Identity("trigger-" + result),
        List.of(new Result(source.nodeId(), source.portId(), new Identity(result), source.revision(),
            10000, 13000L, List.of(targets))));
  }

  static RuntimeDelivery confirm(RuntimeDelivery attempt) {
    return new RuntimeDelivery(2, attempt.committed(), attempt.outputId(), attempt.target(),
        attempt.effectId(), attempt.attemptNo(), attempt.attemptId(),
        new RuntimeDelivery.Confirmation(new Identity("receipt"), 15000));
  }
}
