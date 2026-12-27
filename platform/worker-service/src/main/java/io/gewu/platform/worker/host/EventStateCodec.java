package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import java.io.*;
import java.util.*;

/** 状态归属由分区、分支和原包描述符确定。保留重排原报、动作代次和输出原件，恢复不调用业务包。 */
public final class EventStateCodec implements PublicValueCodec {
  private static final String SCHEMA = "event-state-v2.schema.json";
  private static final PublicValueJsonCodec VALUES = new PublicValueJsonCodec();

  static CodecRef format(String sdk) throws IOException {
    try (var file = EventStateCodec.class.getResourceAsStream("/" + SCHEMA)) {
      if (file == null) throw new IOException("EVENT_SCHEMA_REQUIRED");
      return new CodecRef(new PackageDigest(sdk), new Manifest.Codec("event-state", "PUBLIC_VALUE_CODEC_V1",
          EventStateCodec.class.getName(), "2", new PackagePath(SCHEMA)), PackageDigest.ofBytes(file.readAllBytes()));
    }
  }

  record Value(String descriptor, String namespace, String value) {}
  record Timer(Action action, String payload) {}
  record Node(ManagedFrame.Owner owner, long generation, List<Value> cells, List<Timer> timers) {
    static Node of(ManagedFrame state) {
      var cells = state.states().entrySet().stream().map(e -> new Value(e.getKey().descriptor().stateName(),
          tagged(e.getKey().namespace()), tagged(e.getValue()))).sorted(Comparator.comparing(WorkerPreparationCodec::write)).toList();
      var timers = state.timers().values().stream().map(r -> new Timer(r.action(), tagged(r.payload())))
          .sorted(Comparator.comparing(WorkerPreparationCodec::write)).toList();
      return new Node(state.owner(), state.lastGeneration(), cells, timers);
    }

    ManagedFrame restore(ResolvedNode node, Partition part, Identity subject) {
      var key = new BusinessKey(node.requirements().partition().keyDomain(), subject);
      if (!owner.equals(new ManagedFrame.Owner(part.spaceId(), part.runScope(), part.stageId(), node.nodeId(), key)))
        throw new IllegalStateException("MANAGED_PARTITION_MISMATCH");
      var states = new HashMap<ManagedFrame.Cell, PublicValue>();
      for (var cell : cells) {
        var descriptor = node.stateDescriptors().stream().filter(d -> d.stateName().equals(cell.descriptor()))
            .findFirst().orElseThrow();
        states.put(new ManagedFrame.Cell(descriptor, parsed(cell.namespace())), parsed(cell.value()));
      }
      var slots = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
      for (var timer : timers) {
        var action = timer.action();
        slots.put(new ManagedFrame.Slot(action.slot(), action.domain()),
            new ManagedFrame.Registration(action, parsed(timer.payload())));
      }
      var state = new ManagedFrame(owner, states, slots, generation);
      if (!of(state).equals(this)) throw new IllegalStateException("EVENT_STATE_CONFLICT");
      return state;
    }
  }

  record Branch(Identity id, long sequence, Long through, Long transition, List<Pending> pending, List<Node> nodes,
                Due clock) {}

  record Image(PackageDigest graph, Partition partition, List<Branch> branches, Due clock, long late,
               List<String> outputs) {
    Image {
      List.of(graph, partition);
      branches = List.copyOf(branches);
      outputs = List.copyOf(outputs);
      if (late < 0) throw new IllegalArgumentException("EVENT_STATE_CONFLICT");
    }

    List<Action> actions() {
      return branches.stream().flatMap(b -> b.nodes().stream()).flatMap(n -> n.timers().stream())
          .map(Timer::action).toList();
    }

    Snapshot restore(ResolvedNode node) { return restore(node, null); }

    // 窗口沿用成员分支键，机组另由签发的冻结快照绑定业务键，不能把周期分支当作机组。
    Snapshot restore(ResolvedNode node, Identity group) {
      var restored = new HashMap<Identity, BranchState>();
      long bytes = 0;
      int items = 0;
      for (var branch : branches) {
        var pending = new TreeMap<RuntimeWindow.Order, Pending>();
        for (var item : branch.pending()) {
          pending.put(item.frame().reading().order(), item);
          bytes = Math.addExact(bytes, item.bytes());
          items++;
        }
        var states = new HashMap<Identity, ManagedFrame>();
        for (var entry : branch.nodes()) states.put(node.nodeId(), entry.restore(node, partition, group == null ? branch.id() : group));
        restored.put(branch.id(), new BranchState(branch.sequence(), branch.through(), branch.transition(),
            pending, states, branch.clock()));
      }
      var snapshot = new Snapshot(partition, restored, items, bytes, actions().size(), clock);
      if (!of(graph, snapshot, late, outputs).equals(this)) throw new IllegalStateException("EVENT_STATE_CONFLICT");
      return snapshot;
    }
  }

  static Image of(PackageDigest graph, Snapshot state, long late, List<String> outputs) {
    var branches = new ArrayList<Branch>();
    state.branches().forEach((id, branch) -> {
      var nodes = branch.frames().values().stream().map(Node::of)
          .sorted(Comparator.comparing(n -> n.owner().nodeId().value())).toList();
      branches.add(new Branch(id, branch.sequence(), branch.closedThrough(), branch.lastTransition(),
          List.copyOf(branch.pending().values()), nodes, branch.nextClock()));
    });
    branches.sort(Comparator.comparing(b -> b.id().value()));
    return new Image(graph, state.partition(), branches, state.nextClock(), late, outputs);
  }

  private static String tagged(PublicValue value) { return value == null ? null : VALUES.encodeTagged(value); }
  private static PublicValue parsed(String json) { return json == null ? null : VALUES.decodeTagged(json); }
  static byte[] bytes(Object value) { return WorkerPreparationCodec.write(value).getBytes(UTF_8); }
  static PackageDigest digest(Object value) { return PackageDigest.ofBytes(bytes(value)); }

  static Image read(byte[] encoded) {
    var image = WorkerPreparationCodec.read(encoded, Image.class);
    if (!Arrays.equals(encoded, bytes(image))) throw new IllegalArgumentException("EVENT_STATE_CONFLICT");
    return image;
  }

  @Override public byte[] encode(PublicValue value) {
    if (!(value instanceof PublicValue.BytesValue bytes)) throw new IllegalArgumentException("EVENT_STATE_REQUIRED");
    return bytes(read(bytes.value()));
  }

  @Override public PublicValue decode(byte[] encoded) { return new PublicValue.BytesValue(bytes(read(encoded))); }
}
