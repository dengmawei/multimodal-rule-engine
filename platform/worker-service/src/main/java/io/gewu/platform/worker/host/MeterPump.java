package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import java.time.Clock;
import io.gewu.platform.plan.MeterChannel.*;
import io.gewu.platform.plan.EventChannel.Origin;
import io.gewu.platform.plan.EventChannel.Prepared;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.MeterIngress.Taken;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;

/** 先核对全部授予，再接管独立日志。四个阶段沿各自已确认的前缀重建，不用 Kafka 消费组位置推测进度。 */
final class MeterPump {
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
  private final OperatorPlanAdmission.Compiled admitted;
  private final Clock clock;

  MeterPump(Path workspace, Reserve request, OperatorPlanAdmission.Compiled admitted, EventPackages packages,
            Prepared prepared, Start start, SamplingPump.Local local, RuntimeAccess.Control control,
            Runnable live, Clock clock) throws IOException {
    this.request = request;
    this.admitted = admitted;
    this.clock = clock;
    this.layout = admitted.partitions();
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

    start.requireSource(assets);
    requireCutoffs(command.plan());
    for (int index = 0; index < start.writers().size(); index++) {
      var writer = start.writers().get(index);
      if (writer.index() != index || writer.deliveryEpoch() != 0 || !writer.format().equals(request.format())
          || !prepared.origins().get(index).head().equals(writer.origin()))
        throw new SecurityException("PARTITION_DENIED");
      control.check(start.receipt(), writer.authority());
    }

    // 同一逻辑运行换代后仍按原物理日志定位不可变正文。缺件由接管回放拒绝，不回退到空状态。
    var key = digest(List.of("meter-archive-v2", storage.clusterId(), storage.journalId(),
        prepared.origins().stream().map(Origin::head).toList()));
    root = workspace.resolve("meter-" + key.value().substring(7));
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
      var next = index == 0 ? packages.node(1).nodeId() : null;
      return new EventPartition(journal, archive, layout, request.fingerprint(), packages.node(index), next);
    } catch (RuntimeException | Error failure) {
      journal.close();
      throw failure;
    }
  }

  /** 逐点从发布日历起点连续核对周期和延迟。禁止跳期、错支截止或借用另一支授权。 */
  private void requireCutoffs(ExecutionPlan plan) {
    for (int index : List.of(2, 3)) {
      var spec = plan.nodes().get(index);
      var fields = spec.resolved().canonicalConfig().value().values();
      var ref = new AssetResourceRef(assets.ref().spaceId(), AssetResourceRef.Kind.PRODUCTION_CALENDAR,
          new Identity(((TextValue) fields.get("calendarId")).value()),
          new Revision(((TextValue) fields.get("calendarVersion")).value()));
      var snapshot = spec.resourceSnapshots().get(ref.resourceId());
      var published = (ObjectValue) snapshot.description().values().get("published");
      var calendar = new MeteringResourceJsonCodec().readCalendar(new ConfigurationJsonCodec().resourceJson(published),
          ref, new AssetResourceRef.ReadScope(ref.spaceId(), Set.of(ref)));
      var view = ProductionCalendar.View.valueOf(((TextValue) fields.get("view")).value());
      long delay = ((DecimalValue) fields.get("delayMillis")).value().longValueExact();
      var cursors = new HashMap<String, Long>();
      for (var proof : start.cutoffs()) {
        if (!proof.stage().equals(spec.resolved().nodeId().value())) continue;
        long at = cursors.getOrDefault(proof.member(), calendar.startMillis());
        if (at >= calendar.expiresAtMillis()) throw new SecurityException("METER_CUTOFF_MISMATCH");
        long end = calendar.at(view, at).orElseThrow().period().endMillis();
        if (proof.throughMillis() != end || proof.plannedMillis() != Math.addExact(end, delay))
          throw new SecurityException("METER_CUTOFF_MISMATCH");
        cursors.put(proof.member(), end);
      }
    }
  }

  private void authorize() {
    guard();
    control.meter(start);
  }

  private ManagedTimeHost host(int index, EventPartition partition, List<IngressBranch> branches, MeterInbox inbox) {
    var capacity = request.capacity();
    var limits = new ManagedTimeHost.Limits(branches.size(), storage.maxRecords() * 2, capacity.partitionBytes(),
        Long.MAX_VALUE, Math.toIntExact(Math.min(Integer.MAX_VALUE, capacity.partitionTimers())), 4096, 1024);
    var routes = branches.stream().map(branch -> new ManagedTimeHost.Route(branch, ManagedTimeHost.Mode.ORDERED,
        List.of(partition.node.nodeId()), at -> { throw new IllegalStateException("METER_WINDOW_UNSUPPORTED"); })).toList();
    return new ManagedTimeHost(partition.part, limits, request.target().capabilities(),
        List.of(packages.meter(index, assets, inbox)), routes);
  }

  MeterChannel.Result run() throws Exception {
    long started = System.currentTimeMillis();
    try (var ingress = new MeterIngress(local.kafka(), assets, start.writers().get(0).origin().partition(),
             start, this::authorize);
         var source = open(0); var delta = open(1); var shifts = open(2); var days = open(3);
         var counter = host(1, delta, ingress.branches(), null)) {
      if (delta.size() > source.size()) throw new IllegalStateException("EVENT_INPUT_GAP");
      var shift = new MeterInbox(admitted, delta, shifts, ingress.branches(), clock, this::authorize);
      var day = new MeterInbox(admitted, delta, days, ingress.branches(), clock, this::authorize);
      try (var byShift = host(2, shifts, shift.branches(), shift); var daily = host(3, days, day.branches(), day)) {
        int index = 0;
        while (!ingress.complete()) {
          authorize();
          var cutoff = ingress.cutoff();
          if (cutoff != null) {
            var point = assets.bindings().get(new Identity(cutoff.member())).businessPointId();
            var head = delta.reference(index);
            if (cutoff.stage().equals("shift")) shift.seal(byShift, head, point, cutoff);
            else day.seal(daily, head, point, cutoff);
            ingress.sealed(cutoff);
            continue;
          }

          Taken taken;
          if (index < source.size()) {
            taken = WorkerPreparationCodec.read(source.input(index), Taken.class);
            ingress.restore(taken, index + 1L);
          } else {
            var step = ingress.take(index + 1L);
            taken = step.input();
            authorize();
            take(source, taken);
            step.install().run();
          }
          consume(source, delta, counter, taken, index);
          var original = delta.original(index++);
          shift.take(byShift, original);
          day.take(daily, original);
        }
        if (index != source.size() || index != delta.size()) throw new IllegalStateException("EVENT_INPUT_GAP");
        authorize();
        var pending = new ArrayList<>(shift.pending(assets));
        pending.addAll(day.pending(assets));
        var stages = List.of(source.evidence(), delta.evidence(), shifts.evidence(), days.evidence());
        guard();
        return new MeterChannel.Result(start.digest(), ingress.next(), stages, ingress.lanes(), delta.outputs(),
            shifts.outputs(), days.outputs(), List.copyOf(pending), delta.late, started, System.currentTimeMillis());
      }
    }
  }

  private Calculation cause(Taken input, List<RuntimeCommit.Result> results) {
    var frame = input.frame();
    var domain = packages.node(0).requirements().partition().keyDomain();
    return input.proof() == null ? RuntimeIdentities.sampling(frame.sample(), domain, results)
        : new Calculation(new BusinessKey(domain, frame.subject()), null, new Identity(input.proof().proofId()), results);
  }

  private void take(EventPartition source, Taken input) {
    source.check();
    var frame = input.frame();
    if (input.proof() == null) {
      var event = packages.connect(packages.meterReading(assets, frame));
      var port = new ExecutionPlan.PortRef(source.node.nodeId(), new Identity("out"));
      var result = SamplingFrame.result(port, event, frame.recordedAtMillis(), List.of());
      source.meterSource(bytes(input), cause(input, List.of(result)), event);
    } else source.meterSource(bytes(input), cause(input, List.of()), null);
  }

  private void consume(EventPartition source, EventPartition delta, ManagedTimeHost counter, Taken input, int index) {
    var batch = source.original(index);
    if (batch.routes().size() != 1) throw new IllegalStateException("EVENT_INPUT_GAP");
    var transfer = batch.routes().get(0);
    var frame = input.frame();
    var cause = cause(input, List.of());
    var route = transfer.route();
    var expected = input.proof() == null
        ? PackageDigest.ofBytes(EventPartition.EVENTS.encode(packages.meterReading(assets, frame))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)) : digest(input);
    if (!route.payloadDigest().equals(expected) || !transfer.originalKey().equals(cause.key())
        || !route.destinationKey().equals(cause.key()) || !transfer.triggerId().equals(cause.triggerId())
        || !route.destinationStage().equals(delta.part.stageId()) || !route.destinationPartition().equals(delta.part.partitionId()))
      throw new SecurityException("MANAGED_TRANSFER_MISMATCH");
    var raw = bytes(transfer);
    if (index < delta.size()) {
      if (!Arrays.equals(raw, delta.input(index))) throw new IllegalStateException("EVENT_INPUT_GAP");
      return;
    }

    var offset = input.proof() == null ? frame.reading().report().position().position() : frame.takeoverSeq();
    var trigger = new ResultDelivery.Trigger(assets.stream().ref().sourceInstanceId(), storage.sourcePartition(),
        offset, cause.triggerId(), frame.subject());
    var event = new PartitionScheduler.Event(index, PartitionBatch.Kind.INPUT, trigger, PartitionUpdate.encode(bytes(frame)));
    delta.check();
    delta.managed(raw, cause, counter.apply(delta.state, event), frame.recordedAtMillis(),
        List.of(packages.node(2).nodeId(), packages.node(3).nodeId()));
  }
}
