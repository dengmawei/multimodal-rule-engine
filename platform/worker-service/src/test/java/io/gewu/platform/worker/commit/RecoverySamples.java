package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.sdk.ManagedFrame;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** 上游 42 号固定帧，追加双输入零输出和无输入定时批。工作集由测试宿主按原引用保管。 */
class RecoverySamples extends DeliverySamples implements RuntimeRecovery.Access {
  static class Leased extends RecoverySamples {
    long lease = 1;

    Leased() throws IOException {}

    @Override public void requireWriter(long epoch) {
      if (epoch != lease) throw new SecurityException("DELIVERY_LEASE_DENIED");
    }
  }

  /** 仅模拟交付已提交前缀。换代后旧会话仍在内存中，授权由宿主另行复核。 */
  static final class Prefix implements DeliveryJournal.Log {
    final List<DeliveryJournal.Event> events = new ArrayList<>();

    @Override public void fenceAndReplay(Consumer<DeliveryJournal.Event> reader) { events.forEach(reader); }
    @Override public void append(DeliveryJournal.Event event, Runnable recheck) {
      recheck.run();
      events.add(event);
    }
    @Override public void close() {}
  }

  final byte[] baseState;
  final byte[] inputState = "{\"lastD1\":35,\"lastD2\":42}".getBytes(UTF_8);
  final byte[] timerState = "{\"lastD1\":35,\"lastD2\":42,\"published\":true}".getBytes(UTF_8);
  final Identity progress = new Identity("progress");
  final Identity data = new Identity("data");
  final RuntimeCommit input;
  final RuntimeCommit timer;
  final Boundary head;
  final Authority cut;
  Authority live;

  RecoverySamples() throws IOException {
    super(VECTORS);
    baseState = JsonMapper.builder().build().readTree(Files.readString(VECTORS.resolve("handover.json")))
        .get("stateBytes").stringValue().getBytes(UTF_8);
    cut = new Authority(original, 8, frame.permitId(), Map.of(progress, 18L, data, 7L), frame.stateFormat(), null);
    var digest = frame.inputs().get(0).inputDigest();
    input = new RuntimeCommit(2, original, 8, frame.permitId(), 43,
        List.of(new Input(progress, 18, 19, digest), new Input(data, 7, 11, digest)),
        frame.stateFormat(), PackageDigest.ofBytes(inputState), frame.pendingActions(), List.of(), List.of());
    frames.put(codec.reference(input), input);

    var previous = frame.pendingActions().get(1);
    var reset = new Action(previous.nodeId(), previous.key(), previous.slot(), previous.domain(), 30000, 2);
    timer = new RuntimeCommit(2, codec.reference(input), 8, frame.permitId(), 44, List.of(),
        frame.stateFormat(), PackageDigest.ofBytes(timerState), List.of(frame.pendingActions().get(0), reset),
        List.of(new Calculation(reset.key(), null, new Identity("publish-15000"), List.of())), List.of());
    head = codec.reference(timer);
    frames.put(head, timer);
    live = authority(9, head);
  }

  Authority authority(long epoch, Boundary unresolved) {
    return new Authority(head, epoch, new Identity("permit-" + epoch), Map.of(progress, 19L, data, 11L),
        frame.stateFormat(), unresolved);
  }

  @Override public Authority current() { return live; }

  @Override public byte[] state(Boundary committed) {
    if (head.equals(committed)) return timerState;
    if (codec.reference(input).equals(committed)) return inputState;
    throw new IllegalStateException("UNEXPECTED_STATE_READ");
  }

  RuntimeCheckpoint base(DeliveryJournal delivery) {
    assertEquals(Decision.RESTORE_COMMITTED, delivery.scan(original));
    delivery.reserve(a.effectId(), payload);
    delivery.reconcile(a);
    assertEquals(b, delivery.reserve(b.effectId(), payload));
    return RuntimeCheckpoint.capture(cut, frame, baseState, delivery);
  }

  ManagedFrame managed(List<Action> actions) {
    var partition = head.partition();
    var event = actions.get(0);
    var owner = new ManagedFrame.Owner(partition.spaceId(), partition.runScope(),
        partition.stageId(), event.nodeId(), event.key());
    var timers = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
    for (var action : actions) {
      timers.put(new ManagedFrame.Slot(action.slot(), action.domain()), new ManagedFrame.Registration(action, null));
    }
    return new ManagedFrame(owner, Map.of(), timers, 2);
  }
}
