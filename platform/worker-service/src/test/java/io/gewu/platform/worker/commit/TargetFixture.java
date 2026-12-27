package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

/** 直接使用运行契约的冻结双端样本，控制面、计算原文与存储安全线由夹具提供。 */
class TargetFixture extends DeliverySamples implements TargetDelivery.Access {
  final Binding left = binding(a);
  final Binding right = binding(b);
  final List<Event> events = new ArrayList<>();
  final int bytes = payload.length;
  final Limits one = new Limits(1, bytes);
  final Limits many = new Limits(30, bytes * 30L);
  boolean storage = true;
  boolean authorized = true;
  boolean writer = true;
  boolean revokeAfterReserve;
  boolean loseReservation;
  int reads;

  TargetFixture() throws IOException { super(VECTORS); }

  Binding binding(RuntimeDelivery value) {
    var result = frame.calculations().get(0).results().get(0);
    return new Binding(start.partition(), result.nodeId(), result.portId(),
        value.target().targetId(), value.target().bindingVersion());
  }

  ResultDelivery.Target target(Binding binding) {
    return new ResultDelivery.Target(binding.targetId(), binding.bindingVersion());
  }

  DeliveryJournal journal(long epoch) {
    return new DeliveryJournal(start, epoch, this, new Log() {
      @Override public void fenceAndReplay(Consumer<Event> reader) { events.forEach(reader); }
      @Override public void append(Event event, Runnable recheck) {
        recheck.run();
        events.add(event);
        if (event.kind() == Kind.RESERVE) {
          if (revokeAfterReserve) authorized = false;
          if (loseReservation) throw new IllegalStateException("LOST_RESERVATION");
        }
      }
      @Override public void close() {}
    });
  }

  Boundary reserve(TargetDelivery delivery, Boundary original) {
    var candidate = frames.get(original);
    var positions = new HashMap<Identity, Long>();
    for (var input : candidate.inputs()) positions.put(input.channelId(), input.position());
    var authority = new Authority(candidate.predecessor(), candidate.ownerEpoch(), candidate.permitId(),
        positions, candidate.stateFormat(), null);
    return delivery.reserve(candidate, authority).original();
  }

  @Override public int size(Target target) { return bytes; }
  @Override public byte[] read(Target target) {
    reads++;
    return payload.clone();
  }
  @Override public void requireStorage(RuntimeCommit frame, Usage additions) {
    if (!storage) throw new IllegalStateException("UNSAFE_RETENTION");
  }
  @Override public void requireWriter(long epoch) {
    if (!writer) throw new IllegalStateException("FENCED");
  }
  @Override public void requireDelivery(Binding binding, DeliveryEndpoint endpoint, Operation operation) {
    if (!authorized) throw new IllegalStateException("REVOKED");
  }
}
