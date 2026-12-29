package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.Change;
import io.gewu.platform.worker.host.SamplingStage.State;
import java.util.*;

/** 原生计算帧只由本轮真实回调和上次确认的状态生成。所有正文先归档，帧中保留独立的身份和摘要。 */
final class SamplingFrame {
  record Image(State state, Map<Partition, Boundary> cursors, PackageDigest receipt) {}
  record Snapshot(PackageDigest graph, List<Change> cells, List<Boundary> upstream, PackageDigest receipt) {
    Snapshot {
      Objects.requireNonNull(graph);
      cells = List.copyOf(cells);
      upstream = List.copyOf(upstream);
      if (cells.stream().anyMatch(c -> c.store() != PartitionBatch.Store.STATE || c.replacement() == null)
          || upstream.stream().anyMatch(ref -> ref.commitSeq() == 0))
        throw new IllegalArgumentException("GRAPH_STATE_CONFLICT");
    }
  }

  private static final Identity CLOCK = new Identity("publication-clock");
  private final SamplingKernel kernel;
  private final Partition partition;
  private final PackageDigest base;
  final LogicalPartitionPlan layout;
  private final RuntimeArchive archive;

  SamplingFrame(SamplingKernel kernel, Partition partition, PackageDigest base,
                LogicalPartitionPlan layout, RuntimeArchive archive) {
    this.kernel = kernel;
    this.partition = partition;
    this.base = base;
    this.layout = layout;
    this.archive = archive;
  }

  byte[] encode(Image image) {
    var cells = image.state().cells.values().stream().sorted(Comparator.comparing((Change c) -> c.node().value())
        .thenComparing(c -> c.key().value())).toList();
    var cursors = image.cursors().values().stream()
        .sorted(Comparator.comparing((Boundary b) -> b.partition().stageId().value())
            .thenComparing(b -> b.partition().partitionId().value())).toList();
    var bytes = SamplingFrameCodec.write(new Snapshot(base, cells, cursors, image.receipt()));
    if (bytes.length > WorkerPreparationCodec.MAX_BYTES) throw new IllegalArgumentException("GRAPH_STATE_LIMIT");
    return bytes;
  }

  Image restore(Authority authority, RuntimeJournal journal) {
    var head = authority.head();
    if (head.commitSeq() == 0) {
      if (authority.nextPositions().containsValue(0L)) return new Image(kernel.restore(List.of()), Map.of(), null);
      throw new IllegalStateException("GRAPH_INITIAL_POSITION");
    }

    var frame = journal.committed(head);
    layout.requireFrame(frame);
    var bytes = archive.read(frame.stateDigest());
    var snapshot = SamplingFrameCodec.read(bytes);
    var cursors = new HashMap<Partition, Boundary>();
    for (var ref : snapshot.upstream()) {
      if (ref.commitSeq() == 0 || cursors.put(ref.partition(), ref) != null)
        throw new IllegalArgumentException("GRAPH_INBOX_MISMATCH");
    }
    if (snapshot.receipt() != null) archive.read(snapshot.receipt());
    for (var input : frame.inputs()) archive.read(input.inputDigest());
    var image = new Image(kernel.restore(snapshot.cells()), Map.copyOf(cursors), snapshot.receipt());
    if (!Arrays.equals(bytes, encode(image)) || !frame.pendingActions().equals(actions(image.state())))
      throw new IllegalStateException("GRAPH_STATE_CONFLICT");
    return image;
  }

  private List<Action> actions(State state) {
    var node = kernel.topology.stage.nodeIds().get(0);
    return state.ticks.stream().map(t -> new Action(node, new BusinessKey(kernel.topology.domain(), t.key()),
        CLOCK, RuntimeWindow.Domain.RUNTIME_CLOCK, t.at(), t.at() / kernel.period)).toList();
  }

  RuntimeCommit prepare(Authority before, State prior, SamplingKernel.Evaluation work,
                        byte[] state, List<Input> inputs) {
    var results = new ArrayList<Result>();
    Calculation calculation;
    if (work.reading() == null) {
      var action = actions(prior).get(0);
      var trigger = RuntimeIdentities.actionId(partition, action);
      if (!work.deliveries().isEmpty()) {
        var port = kernel.topology.incoming.get(0).edge().from();
        results.add(new Result(port.nodeId(), port.portId(), trigger, new Revision("1"),
            action.dueMillis(), action.dueMillis(), targets(work)));
      }
      calculation = new Calculation(action.key(), null, trigger, results);
    } else {
      for (var entry : work.produced().entrySet()) {
        for (var produced : entry.getValue())
          results.add(result(entry.getKey(), produced.event(), work.reading().clock(), List.of()));
      }
      if (kernel.role() == ExecutionPlan.Role.SINK) {
        var port = kernel.topology.incoming.get(0).edge().from();
        var event = work.reading().inputs().get(0).event();
        results.add(result(port, event, work.reading().clock(), targets(work)));
      }
      calculation = RuntimeIdentities.sampling(work.reading().sample(), kernel.topology.domain(), results);
    }

    var calculations = List.of(calculation);
    var handoffs = new ArrayList<Handoff>();
    if (!work.produced().isEmpty()) {
      var trigger = work.produced().values().iterator().next().get(0).result().trigger();
      if (!trigger.triggerId().equals(calculation.triggerId())) throw new IllegalArgumentException("GRAPH_TRIGGER_CONFLICT");
      for (var message : kernel.topology.send(work.reading(), trigger, work.produced())) {
        var digest = retain(PartitionUpdate.decode(message.payload()));
        handoffs.add(layout.handoff(partition, calculations, 0, message.stage(), digest));
      }
    }

    var frame = new RuntimeCommit(2, before.head(), before.ownerEpoch(), before.permitId(),
        Math.incrementExact(before.head().commitSeq()), inputs, before.stateFormat(), PackageDigest.ofBytes(state),
        actions(work.state()), calculations, handoffs);
    layout.requireFrame(frame);
    frame.requireAppend(before);
    return frame;
  }

  /** 逐报追加的结果键取 SDK 事件身份，含原触发、节点、端口及端口内序号。修订型窗口走受管窗口宿主。 */
  static Result result(ExecutionPlan.PortRef port, EventRecord event, long clock, List<Target> targets) {
    if (!(event.change() instanceof RecordChange.Append)) throw new IllegalArgumentException("GRAPH_APPEND_REQUIRED");
    return new Result(port.nodeId(), port.portId(), event.eventId(), new Revision("1"),
        event.eventTime().instant().toEpochMilli(), clock, targets);
  }

  private PackageDigest retain(byte[] bytes) {
    var digest = PackageDigest.ofBytes(bytes);
    archive.retain(digest, bytes);
    return digest;
  }

  private List<Target> targets(SamplingKernel.Evaluation work) {
    var targets = new ArrayList<Target>();
    for (var output : work.deliveries()) {
      var destination = output.delivery().target();
      var digest = retain(PartitionUpdate.decode(output.payload()));
      if (!output.delivery().payloadDigest().equals(digest)) throw new IllegalArgumentException("GRAPH_PAYLOAD_CONFLICT");
      targets.add(new Target(destination.targetId(), destination.bindingVersion(), new Identity(digest.value()), digest));
    }
    for (var point : work.points()) {
      var digest = retain(PartitionUpdate.decode(point.payload()));
      targets.add(new Target(point.point(), new Revision(point.binding().value()), new Identity(digest.value()), digest));
    }
    return List.copyOf(targets);
  }
}
