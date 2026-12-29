package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.AlarmChannel.*;
import io.gewu.platform.plan.EventChannel.Origin;
import io.gewu.platform.plan.EventChannel.Prepared;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.AlarmIngress.Taken;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;

/** 先核对全部授予，再接管独立日志。五个阶段沿各自已确认的前缀重建，不用 Kafka 消费组位置推测进度。 */
final class AlarmPump {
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
  private final Identity branch;
  private final BusinessKey group;
  private final long width;
  private final long begin;

  AlarmPump(Path workspace, Reserve request, LogicalPartitionPlan layout, EventPackages packages, Prepared prepared,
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

    start.requirePlan(command, assets);
    group = new BusinessKey(new Identity("groups"), assets.ref().groupId());
    var config = packages.node(4).canonicalConfig().value().values();
    branch = new Identity(((TextValue) config.get("branch")).value());
    var window = (ObjectValue) config.get("window");
    begin = Long.parseLong(((TextValue) window.values().get("startMillis")).value());
    width = Math.subtractExact(Long.parseLong(((TextValue) window.values().get("endMillis")).value()), begin);

    for (int index = 0; index < start.writers().size(); index++) {
      var writer = start.writers().get(index);
      if (writer.index() != index || !writer.format().equals(request.format())
          || writer.deliveryEpoch() != 0 && !writer.equals(start.deliveryWriter())
          || !prepared.origins().get(index).head().equals(writer.origin()))
        throw new SecurityException("PARTITION_DENIED");
      control.check(start.receipt(), writer.authority());
    }
    if (start.delivery() != null) AlarmDeliverySession.requireFresh(start, request.fingerprint(), control);

    // 同一逻辑运行换代后仍按原物理日志定位不可变正文。缺件由接管回放拒绝，不回退到空状态。
    var key = digest(List.of("alarm-archive-v2", storage.clusterId(), storage.journalId(),
        prepared.origins().stream().map(Origin::head).toList()));
    root = workspace.resolve("alarm-" + key.value().substring(7));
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
    AlarmOutbox delivery = null;
    try {
      var next = index == 4 ? null : packages.node(index + 1).nodeId();
      if (start.delivery() != null && writer.equals(start.deliveryWriter())) {
        var receipts = new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
            new TopicPartition(storage.journalTopic(), writer.index() * 2 + 1));
        delivery = AlarmOutbox.bind(start, request.fingerprint(), packages.node(index), local, receipts, archive,
            journal, access, control);
      }
      return new EventPartition(journal, archive, layout, request.fingerprint(), packages.node(index), next,
          group.value(), null, delivery);
    } catch (RuntimeException | Error failure) {
      try {
        if (delivery != null) delivery.close();
      } finally {
        journal.close();
      }
      throw failure;
    }
  }

  private ManagedTimeHost host(int index, EventPartition partition, AlarmIngress ingress) {
    var capacity = request.capacity();
    var limits = new ManagedTimeHost.Limits(1, storage.maxRecords(), capacity.partitionBytes(), Long.MAX_VALUE,
        Math.toIntExact(Math.min(Integer.MAX_VALUE, capacity.partitionTimers())), 4096, 1024);
    var route = new ManagedTimeHost.Route(ingress.branch(), ManagedTimeHost.Mode.ORDERED,
        List.of(partition.node.nodeId()), at -> {
          var anchor = Math.subtractExact(at, Math.floorMod(Math.subtractExact(at, begin), width));
          return new RuntimeWindow(2, branch, anchor, Math.addExact(anchor, width),
              RuntimeWindow.Policy.STRICT, RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
        });
    return new ManagedTimeHost(partition.part, limits, request.target().capabilities(),
        List.of(packages.binding(index, assets)), List.of(route));
  }

  private void authorize() {
    guard();
    control.alarm(start);
  }

  AlarmChannel.Result run() throws Exception {
    long started = System.currentTimeMillis();
    try (var ingress = new AlarmIngress(local.kafka(), assets, start.writers().get(0).origin().partition(),
             start, branch, this::authorize);
         var source = open(0); var condition = open(1); var alarm = open(2); var mapping = open(3); var count = open(4);
         var lifecycle = host(2, alarm, ingress); var mapper = host(3, mapping, ingress); var counter = host(4, count, ingress)) {
      var partitions = List.of(source, condition, alarm, mapping, count);
      var hosts = List.of(lifecycle, mapper, counter);
      var parser = new AlarmSource(assets, packages, source, group);
      int steps = 0;
      var markers = new ArrayList<BranchTimeline.Frame>();
      // 恢复时重核每个签发位置及原批交接，已完成的阶段只核对输入，不重复调用包。
      for (int i = 0; i < source.size(); i++) {
        var taken = WorkerPreparationCodec.read(source.input(i), Taken.class);
        ingress.restore(taken, i + 1L);
        parser.take(taken, true);
        if (taken.frame().marker() != null) markers.add(taken.frame());
      }
      // 先核完整来源前缀和拓扑顺序，防止后续证明冲突时先补写了一个派生阶段。
      int available = markers.size();
      for (var partition : partitions.subList(1, partitions.size())) {
        if (partition.size() > available) throw new IllegalStateException("EVENT_INPUT_GAP");
        available = partition.size();
      }
      for (var marker : markers) forward(partitions, hosts, marker, steps++);

      while (!ingress.complete()) {
        if (ingress.atContinuation()) {
          // 原分区内继续，不能在前缀未交接完或原许可失效时读取后段。
          authorize();
          for (var partition : partitions) partition.check();
          for (var partition : partitions.subList(1, partitions.size()))
            if (partition.size() != steps) throw new IllegalStateException("EVENT_INPUT_GAP");
        }
        var step = ingress.take(source.size() + 1L);
        authorize();
        parser.take(step.input(), false);
        step.install().run();
        var frame = step.input().frame();
        if (frame.marker() != null) forward(partitions, hosts, frame, steps++);
      }
      authorize();
      var stages = partitions.stream().map(EventPartition::evidence).toList();
      // 先完成内部映射与计数的计算提交。目标未决时保留原计算头，禁止按审计图返回成功。
      if (start.delivery() != null) {
        alarm.publishAlarm(stages.get(start.deliveryWriter().index()).head());
        authorize();
      }
      guard();
      return new AlarmChannel.Result(start.digest(), ingress.next(), stages, ingress.lanes(),
          alarm.outputs(), count.outputs(), source.late, started, System.currentTimeMillis());
    }
  }

  private void forward(List<EventPartition> partitions, List<ManagedTimeHost> hosts,
                       BranchTimeline.Frame frame, int step) {
    var cause = new Calculation(group, null, AlarmBatch.trigger(frame), List.of());
    long clock = frame.recordedAtMillis();
    for (int index = 1; index < partitions.size(); index++) {
      var previous = partitions.get(index - 1);
      var target = partitions.get(index);
      int offset = index == 1 ? Math.toIntExact(frame.takeoverSeq() - 1) : step;
      var batch = previous.confirmed(offset, request, target.part, frame);
      var raw = batch.identity();
      if (step < target.size()) {
        if (!Arrays.equals(raw, target.input(step))) throw new IllegalStateException("EVENT_INPUT_GAP");
        continue;
      }
      if (step != target.size()) throw new IllegalStateException("EVENT_INPUT_GAP");

      authorize();
      target.check();
      var outputs = new ArrayList<AlarmBatch.Output>();
      var snapshot = target.state;
      if (index == 1) {
        for (var item : batch.items()) {
          var event = packages.evaluate(item.event(), clock);
          outputs.add(new AlarmBatch.Output(null, item.transfer().triggerId(), event));
        }
        var state = new ManagedTimeHost.BranchState(frame.takeoverSeq(), frame.closedThrough(), null,
            new TreeMap<>(), Map.of(), null);
        snapshot = new ManagedTimeHost.Snapshot(target.part, Map.of(branch, state), 0, 0, 0, null);
      } else {
        var result = hosts.get(index - 2).confirmed(snapshot, batch);
        snapshot = result.state();
        for (var output : result.outputs()) {
          if (!output.owner().key().equals(group) || !"out".equals(output.port()))
            throw new SecurityException("ALARM_OUTPUT_MISMATCH");
          var id = digest(List.of("alarm-event-v1", target.part, output.owner(), output.trigger(), output.port(),
              outputs.size()));
          var event = new EventRecord(new Identity(id.value()), output.value(), Map.of());
          outputs.add(new AlarmBatch.Output(null, output.trigger(), event));
        }
      }
      target.alarm(raw, snapshot, 0, clock, cause, outputs);
    }
  }
}
