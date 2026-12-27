package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.EventIngress.Taken;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;

/** 先核对全部授予，再接管独立日志。三个阶段沿各自已确认的前缀重建，不用 Kafka 消费组位置推测进度。 */
final class EventPump {
  private final Reserve request;
  private final LogicalPartitionPlan layout;
  private final EventPackages packages;
  private final Start start;
  private final SamplingChannel.Storage storage;
  private final SamplingPump.Local local;
  private final RuntimeAccess.Control control;
  private final Runnable live;
  private final AssetBindingSnapshot assets;
  private final RuntimeArchive archive;
  private final Path root;
  private final long end;
  private final long begin;

  EventPump(Path workspace, Reserve request, LogicalPartitionPlan layout, EventPackages packages, Prepared prepared,
            Start start, SamplingPump.Local local, RuntimeAccess.Control control, Runnable live) throws IOException {
    this.request = request;
    this.layout = layout;
    this.packages = packages;
    this.start = start;
    this.storage = start.storage();
    this.local = local;
    this.control = control;
    this.live = live;
    assets = request.assets();
    var command = request.command();
    if (!storage.spaceId().equals(command.spaceId()) || !storage.runId().equals(command.runId())
        || !storage.planFingerprint().equals(command.plan().planFingerprint().value())
        || !request.host().equals(start.host()) || !prepared.receipt().equals(start.receipt()))
      throw new SecurityException("CHANNEL_SCOPE_MISMATCH");

    var window = (ObjectValue) packages.node(1).canonicalConfig().value().values().get("window");
    begin = Long.parseLong(((TextValue) window.values().get("startMillis")).value());
    end = Long.parseLong(((TextValue) window.values().get("endMillis")).value());
    if (start.marks().stream().anyMatch(mark -> mark.throughMillis() != end))
      throw new SecurityException("INVALID_CUTOFF_PROOF");

    for (int index = 0; index < start.writers().size(); index++) {
      var writer = start.writers().get(index);
      if (writer.index() != index || writer.deliveryEpoch() != 0 || !writer.format().equals(request.format())
          || !prepared.origins().get(index).head().equals(writer.origin()))
        throw new SecurityException("PARTITION_DENIED");
      control.check(start.receipt(), writer.authority());
    }

    // 同一逻辑运行换代后仍按原物理日志定位不可变正文。缺件由接管回放拒绝，不回退到空状态。
    var key = digest(List.of("event-archive-v2", storage.clusterId(), storage.journalId(),
        prepared.origins().stream().map(Origin::head).toList()));
    root = workspace.resolve("event-" + key.value().substring(7));
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root);
    archive = new RuntimeArchive(root, WorkerPreparationCodec.MAX_BYTES);
    guard();
  }

  private void guard() {
    live.run();
    try {
      if (Files.getFileStore(root).getUsableSpace() < storage.reserveBytes())
        throw new IllegalStateException("CHANNEL_STORAGE_UNAVAILABLE");
    } catch (IOException failure) {
      throw new IllegalStateException("CHANNEL_STORAGE_UNAVAILABLE", failure);
    }
  }

  private EventPartition open(int index) {
    var writer = start.writers().get(index);
    var access = new RuntimeAccess(start.receipt(), writer.authority(), control, this::guard);
    var log = new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
        new TopicPartition(storage.journalTopic(), writer.index() * 2));
    var journal = access.open(local.kafka(), log, archive, writer.origin());
    try {
      var next = index == 2 ? null : packages.node(index + 1).nodeId();
      return new EventPartition(journal, archive, layout, request.fingerprint(), packages.node(index), next);
    } catch (RuntimeException | Error failure) {
      journal.close();
      throw failure;
    }
  }

  private ManagedTimeHost host(EventPartition partition, EventIngress ingress) {
    var capacity = request.capacity();
    var limits = new ManagedTimeHost.Limits(assets.members().size(), storage.maxRecords(), capacity.partitionBytes(),
        end - begin, Math.toIntExact(Math.min(Integer.MAX_VALUE, capacity.partitionTimers())), 4096, 1024);
    var routes = ingress.branches().stream().map(branch -> new ManagedTimeHost.Route(branch,
        ManagedTimeHost.Mode.ORDERED, List.of(partition.node.nodeId()), at -> new RuntimeWindow(2,
        branch.branchId(), begin, end, branch.policy(), branch.progress(), null, null))).toList();
    return new ManagedTimeHost(partition.part, limits, request.target().capabilities(),
        List.of(packages.binding(1, assets)), routes);
  }

  EventChannel.Result run() throws Exception {
    long started = System.currentTimeMillis();
    try (var ingress = new EventIngress(local.kafka(), assets, start.writers().get(0).origin().partition(),
             start, () -> { guard(); control.event(start); });
         var source = open(0); var window = open(1); var equal = open(2);
         var host = host(window, ingress);
         var association = new ManagedNode(equal.part, packages.binding(2, assets), request.target().capabilities())) {
      association.open();
      for (int i = 0; i < source.size(); i++)
        ingress.restore(WorkerPreparationCodec.read(source.input(i), Taken.class), i + 1L);
      var pending = window.remaining(source);
      var groups = equal.remaining(window);
      for (var message : groups) associate(equal, association, message);
      for (var message : pending) accept(window, host, message);
      for (var message : equal.remaining(window)) associate(equal, association, message);

      while (!ingress.complete()) {
        var step = ingress.take(source.size() + 1L);
        guard();
        control.event(start);
        take(source, step.input());
        step.install().run();
        for (var message : window.remaining(source)) accept(window, host, message);
        for (var message : equal.remaining(window)) associate(equal, association, message);
      }
      control.event(start);
      var stages = List.of(source.evidence(), window.evidence(), equal.evidence());
      guard();
      return new EventChannel.Result(start.digest(), ingress.next(), stages, ingress.lanes(), equal.outputs(),
          window.late, started, System.currentTimeMillis());
    }
  }

  private void take(EventPartition source, Taken input) {
    var frame = input.frame();
    var domain = source.node.requirements().partition().keyDomain();
    if (frame.action() == BranchTimeline.Action.DATA) {
      var event = packages.source(assets, frame);
      var result = SamplingFrame.result(new ExecutionPlan.PortRef(source.node.nodeId(), new Identity("out")),
          event, frame.recordedAtMillis(), List.of());
      source.source(input, event, RuntimeIdentities.sampling(frame.sample(), domain, List.of(result)));
    } else {
      source.source(input, null, new Calculation(new BusinessKey(domain, frame.subject()), null,
          new Identity(input.proof().proofId()), List.of()));
    }
  }

  private void accept(EventPartition window, ManagedTimeHost host, EventPartition.Message message) {
    var frame = message.payload().source().frame();
    var proof = message.proof();
    var key = proof.route().destinationKey();
    var data = frame.action() == BranchTimeline.Action.DATA;
    if (!key.value().equals(frame.subject()) || !proof.originalKey().equals(key)
        || !Objects.equals(message.payload().event(), data ? EventPartition.EVENTS.encode(packages.reading(assets, frame)) : null))
      throw new IllegalArgumentException("MANAGED_TRANSFER_MISMATCH");

    var trigger = new ResultDelivery.Trigger(assets.stream().ref().sourceInstanceId(), storage.sourcePartition(),
        data ? frame.reading().report().position().position() : frame.takeoverSeq(), proof.triggerId(), frame.subject());
    var event = new PartitionScheduler.Event(window.size(), PartitionBatch.Kind.INPUT, trigger,
        PartitionUpdate.encode(bytes(frame)));
    var cause = data ? RuntimeIdentities.sampling(frame.sample(), key.domain(), List.of())
        : new Calculation(key, null, proof.triggerId(), List.of());
    if (!cause.triggerId().equals(proof.triggerId())) throw new SecurityException("MANAGED_TRANSFER_MISMATCH");
    window.managed(message.identity(), cause, host.apply(window.state, event), frame.recordedAtMillis());
  }

  private void associate(EventPartition equal, ManagedNode node, EventPartition.Message message) {
    var proof = message.proof();
    var group = proof.route().destinationKey();
    if (!group.value().equals(assets.ref().groupId()) || !assets.members().contains(proof.originalKey().value()))
      throw new SecurityException("PARTITION_DENIED");
    var state = equal.state;
    var previous = state.branches().get(group.value());
    var original = previous == null ? node.empty(group.value()) : previous.frames().get(equal.node.nodeId());
    var input = new InputEvent("in", EventPartition.EVENTS.decode(message.payload().event()));
    var emissions = new ArrayList<ManagedTimeHost.Emission>();
    long clock = message.payload().recordedAt();
    var updated = node.transfer(original, new ManagedCallbacks.Observation(clock, null, null), proof, input, emissions, 1);
    if (!updated.timers().isEmpty()) throw new IllegalStateException("MEMBER_COMPLETION_REQUIRED");
    var branch = new ManagedTimeHost.BranchState(equal.size() + 1L, null, null, new TreeMap<>(),
        Map.of(equal.node.nodeId(), updated), null);
    var candidate = new ManagedTimeHost.Snapshot(equal.part, Map.of(group.value(), branch), 0, 0, 0, null);
    equal.managed(message.identity(), new Calculation(group, null, proof.triggerId(), List.of()),
        new ManagedTimeHost.Result(candidate, ManagedTimeHost.Decision.ACCEPTED, emissions), clock);
  }
}
