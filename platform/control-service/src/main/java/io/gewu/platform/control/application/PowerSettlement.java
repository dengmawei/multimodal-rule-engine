package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.PowerChannel.*;
import io.gewu.platform.plan.PowerPlan;
import java.util.*;
import java.util.function.Predicate;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 独立按原计算帧、设备键和窗口核销。缺测仍是合法事件，只有同一效果的原尝试确认才表示生效。 */
final class PowerSettlement {
  private PowerSettlement() {}

  static Set<RuntimeCommit.Boundary> frames(Result result) {
    require(result.settlements().size() <= 128, "POWER_EFFECT_COUNT_MISMATCH");
    var codec = new RuntimeJsonCodec();
    var refs = new HashSet<RuntimeCommit.Boundary>();
    for (var proof : result.settlements()) refs.add(codec.reference(codec.read(proof.frame(), RuntimeCommit.class)));
    return Set.copyOf(refs);
  }

  static List<PowerDispatch.Effect> verify(Start start, Result result, Predicate<RuntimeCommit.Boundary> committed) {
    var proofs = result.settlements();
    if (start.delivery() == null) {
      require(proofs.isEmpty(), "POWER_DELIVERY_DENIED");
      return List.of();
    }
    require(proofs.size() == result.values().size(), "POWER_EFFECT_COUNT_MISMATCH");
    var codec = new RuntimeJsonCodec();
    var events = new EventRecordJsonCodec();
    var effects = new ArrayList<PowerDispatch.Effect>();
    var windows = new HashSet<List<?>>();
    var identities = new HashSet<Identity>();
    var writer = start.writers().get(1);
    var partition = writer.origin().partition();
    for (int i = 0; i < proofs.size(); i++) {
      var proof = proofs.get(i);
      var frame = codec.read(proof.frame(), RuntimeCommit.class);
      var ref = codec.reference(frame);
      require(partition.equals(ref.partition()) && writer.epoch() == ref.ownerEpoch()
          && writer.permit().equals(frame.permitId()) && ref.commitSeq() <= result.stages().get(1).next()
          && committed.test(ref), "POWER_COMMIT_UNPROVEN");
      start.requireTargets(frame);

      var body = result.values().get(i);
      var event = events.decode(body);
      var member = new Identity(((PublicValue.TextValue) event.entityKey()).value());
      var fields = event.payload().values();
      require("powerIntegral".equals(event.recordKind()) && windows.add(List.of(member, fields.get("start"),
          fields.get("end"))) && result.lanes().stream().anyMatch(l -> l.branch().equals(member.value())),
          "POWER_EFFECT_CONFLICT");
      var calculation = frame.calculations().stream().filter(c -> c.key().value().equals(member)
          && c.results().stream().anyMatch(r -> r.resultKey().equals(event.eventId()))).findFirst().orElseThrow();
      var output = calculation.results().stream().filter(r -> r.resultKey().equals(event.eventId()))
          .findFirst().orElseThrow();
      var target = start.delivery().payload(event.eventId(), body.getBytes(UTF_8));
      require(output.nodeId().equals(PowerPlan.INTEGRAL) && output.targets().equals(List.of(target))
          && output.effectiveAtMillis() == event.eventTime().instant().toEpochMilli(), "POWER_EFFECT_CONFLICT");
      var effect = RuntimeIdentities.effectId(RuntimeIdentities.outputId(partition, calculation.key(), output), target);
      require(identities.add(effect), "POWER_EFFECT_CONFLICT");

      String status = "PENDING";
      if (proof.attempt() != null) {
        var attempt = codec.read(proof.attempt(), RuntimeDelivery.class);
        require(attempt.attemptNo() == 1 && effect.equals(attempt.effectId()), "POWER_ATTEMPT_MISMATCH");
        codec.requireDelivery(frame, new RuntimeCommit.Lookup(2, ref, RuntimeCommit.Outcome.COMMITTED), attempt);
        status = attempt.status().name();
      }
      effects.add(new PowerDispatch.Effect(event.eventId().value(), effect.value(), status));
    }
    return List.copyOf(effects);
  }
}
