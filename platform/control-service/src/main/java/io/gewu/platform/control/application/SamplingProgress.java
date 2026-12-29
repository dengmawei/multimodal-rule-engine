package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.Scope;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.*;
import java.util.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 记录有界接管的真实截面。实时采样只开放具有完整来源和结果凭证的原时点。 */
final class SamplingProgress {
  private SamplingProgress() {}

  /** 事件窗口采用被批准的样本区间与真实截止。只有末帧能由权威日志回查时才对外展示。 */
  static ManagedStageSession window(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SourceObservation source, SamplingLifecycle.Ready ready,
      Scope scope, EventChannel.Start start, EventChannel.Result result) {
    var config = ready.command().plan().nodes().get(1).resolved().canonicalConfig().value();
    var definition = (PublicValue.ObjectValue) config.values().get("window");
    long end = Long.parseLong(((PublicValue.TextValue) definition.values().get("endMillis")).value());
    require(start.marks().stream().allMatch(mark -> mark.throughMillis() == end), "OBSERVATION_SCOPE_MISMATCH");
    long cutoff = start.marks().stream().mapToLong(EventChannel.Mark::plannedMillis).max().orElseThrow();
    return event(runs, partitions, observations, source, ready, scope, start.host(), start.writers(),
        start.storage().sourcePartition(), result.nextOffset(), result.stages(), result.lanes(),
        result.started(), result.observed(), cutoff, null, Map.of());
  }

  /** 严格统计按最慢成员的已核实进度展示。空读、单台超前和漏报都不能补出整组最终进度。 */
  static ManagedStageSession alarm(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SourceObservation source, SamplingLifecycle.Ready ready,
      Scope scope, AlarmChannel.Start start, AlarmChannel.Result result) {
    var progress = new HashMap<Identity, Long>();
    for (var mark : start.marks()) progress.put(new Identity(mark.member()), mark.throughMillis());
    return event(runs, partitions, observations, source, ready, scope, start.host(), start.writers(),
        start.storage().sourcePartition(), result.nextOffset(), result.stages(), result.lanes(),
        result.started(), result.observed(), null, Collections.min(progress.values()), progress);
  }

  /** 表底入口只报告受信进度。班日分支仅在有同一分区已提交的定稿原件时展示最终状态。 */
  static ManagedStageSession meter(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SourceObservation source, SamplingLifecycle.Ready ready,
      Scope scope, MeterChannel.Start start, MeterChannel.Result result) {
    var progress = new HashMap<Identity, Long>();
    for (var mark : start.marks()) progress.put(new Identity(mark.member()), mark.throughMillis());
    var calendar = MeterAdmission.calendar(ready.command().plan());
    var host = start.host();
    var writers = start.writers();
    var stages = result.stages();
    var sourceLanes = result.lanes();
    long nextOffset = result.nextOffset();
    int partition = start.storage().sourcePartition();
    long finished = result.observed();
    var parent = ready.current().state();
    var tenant = parent.scope();
    var owner = new PointRunObservations.Scope(tenant.tenant(), tenant.org(), tenant.space(), tenant.service());
    var graph = new GraphRef(scope.space().value(), parent.graph(), parent.run().revision());
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    var members = new HashSet<>(snapshot.members());
    var owners = new HashMap<Identity, Identity>();
    snapshot.bindings().forEach((member, binding) -> owners.put(binding.businessPointId(), member));
    members.addAll(owners.keySet());
    var pending = new HashSet<List<String>>();
    for (var row : result.pending()) {
      require(snapshot.members().contains(new Identity(row.member()))
          && pending.add(List.of(row.stage(), row.member()))
          && (row.firstTakenAtMillis() == null || row.firstTakenAtMillis() <= finished),
          "METER_QUEUE_MISMATCH");
    }
    require(pending.size() == 2 * snapshot.members().size(), "METER_QUEUE_MISMATCH");
    var stream = snapshot.stream().ref();
    var raw = source == null ? null : source.backup(tenant.space(), stream.sourceInstanceId().value());
    var backup = raw == null || !raw.query().workerId().equals(host.workerId())
        ? null : new StageProgress.Backup(raw, null);
    long observed = System.currentTimeMillis();
    require(finished <= observed && result.started() <= finished
        && progress.keySet().equals(Set.copyOf(snapshot.members())), "OBSERVATION_SCOPE_MISMATCH");
    var session = new ManagedStageSession(runs, partitions, observations, owner, scope, graph,
        new Identity(parent.run().version()), members, Set.of(stream.sourceInstanceId()), Set.of(), null, null);
    try {
      var codec = new RuntimeJsonCodec();
      for (var stage : stages) {
        var head = stage.head();
        var frame = codec.read(stage.evidence().frame(), RuntimeCommit.class);
        require(codec.reference(frame).equals(head) && !frame.calculations().isEmpty(), "COMPUTE_HEAD_MISMATCH");
        var writer = writers.stream().filter(w -> w.origin().partition().equals(head.partition()))
            .findFirst().orElseThrow();
        var authority = new RuntimeCommit.Authority(head, writer.epoch(), writer.permit(),
            Map.of(new Identity("input"), stage.next()), writer.format(), null);
        var compute = StageProgress.Compute.from(authority, null, null, null, null);
        var calc = frame.calculations().get(0);
        var event = calc.triggerId() == null ? calc.sampleGroupId() : calc.triggerId();
        var point = calc.key().value();
        var ownerId = owners.get(point);
        require(ownerId != null, "METER_KEY_OUT_OF_SCOPE");
        boolean shift = compute.stageId().equals("shift");
        boolean strict = !shift && !compute.stageId().equals("day");
        Long through = strict ? progress.get(ownerId) : null;
        Long cutoff = null;
        long begin = calendar.startMillis();
        long end = strict ? Math.min(through, calendar.expiresAtMillis()) : 0L;
        boolean done = strict;
        if (!strict) {
          var cut = start.cutoffs().stream().filter(c -> c.stage().equals(compute.stageId())
              && c.member().equals(ownerId.value())).reduce((left, right) -> right).orElseThrow();
          var view = shift ? ProductionCalendar.View.SHIFT : ProductionCalendar.View.NATURAL_DAY;
          end = cut.throughMillis();
          begin = calendar.at(view, end - 1).orElseThrow().period().startMillis();
          cutoff = cut.plannedMillis();
          require(cutoff <= finished, "METER_CUTOFF_MISMATCH");
          var codecEvent = new io.gewu.platform.json.EventRecordJsonCodec();
          for (var item : shift ? result.shifts() : result.days()) {
            var eventRecord = codecEvent.decode(item);
            if (eventRecord.entityKey().equals(new PublicValue.TextValue(point.value()))
                && eventRecord.recordKind().equals("periodFinal")
                && new PublicValue.Int64Value(end).equals(eventRecord.payload().values().get("end"))) done = true;
          }
        }
        var context = new Context(graph, scope.run().value(), calc.key().value().value(),
            stream.sourceInstanceId().value(), compute.stageId(), event.value(), begin, end, observed);
        StageProgress.Source input = null;
        if ("source".equals(compute.stageId())) {
          var devices = new HashSet<>(snapshot.members());
          var lanes = new ArrayList<StageProgress.Lane>();
          for (var lane : sourceLanes) {
            var member = new Identity(lane.branch());
            require(devices.remove(member) && snapshot.bindings().get(member).deviceId().value().equals(lane.device())
                && lane.next() == nextOffset && lane.partition() == partition,
                "OBSERVATION_SCOPE_MISMATCH");
            require(!lane.blocking() && Objects.equals(lane.progress(), progress.get(member)),
                "MARKER_RECEIPT_MISMATCH");
            lanes.add(new StageProgress.Lane(lane.partition(), lane.device(), lane.next(), lane.firstReceivedAt(),
                  lane.progress(), lane.idle(), lane.blocking()));
          }
          require(devices.isEmpty(), "OBSERVATION_SCOPE_MISMATCH");
          input = new StageProgress.Source(stream.spaceId().value(), stream.sourceInstanceId().value(),
              stream.streamId().value(), stream.streamRevision().value(), stream.parserRevision().value(),
              context.objectId(), context.objectId(), RuntimeWindow.Policy.STRICT,
              lanes, null);
        }
        var window = new StageProgress.Window(context, strict ? Branch.COMPLETE : Branch.TIMELY,
            done ? State.FINAL : State.WAITING, cutoff, through,
            done ? Commit.COMMITTED : Commit.NOT_COMMITTED, List.of());
        var timers = StageProgress.Timers.from(frame.pendingActions(), null, finished);
        session.record(host, authority, new StageProgress(window, input, compute, timers,
            null, List.of(), backup));
      }
      return session;
    } catch (RuntimeException failure) {
      session.close();
      throw failure;
    }
  }

  private static ManagedStageSession event(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SourceObservation source, SamplingLifecycle.Ready ready,
      Scope scope, WorkerPreparation.IdentityProof host, List<SamplingChannel.Writer> writers,
      int partition, long nextOffset, List<SamplingChannel.Stage> stages, List<SamplingChannel.Lane> sourceLanes,
      long started, long finished, Long cutoff, Long through, Map<Identity, Long> progress) {
    boolean strict = AlarmPlan.uses(ready.command().plan());
    var parent = ready.current().state();
    var tenant = parent.scope();
    var owner = new PointRunObservations.Scope(tenant.tenant(), tenant.org(), tenant.space(), tenant.service());
    var graph = new GraphRef(scope.space().value(), parent.graph(), parent.run().revision());
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    var members = new HashSet<>(snapshot.members());
    members.add(snapshot.ref().groupId());
    var stream = snapshot.stream().ref();
    var raw = source == null ? null : source.backup(tenant.space(), stream.sourceInstanceId().value());
    var backup = raw == null || !raw.query().workerId().equals(host.workerId())
        ? null : new StageProgress.Backup(raw, null);
    var config = ready.command().plan().nodes().get(strict ? 4 : 1).resolved().canonicalConfig().value();
    var definition = (PublicValue.ObjectValue) config.values().get("window");
    long begin = Long.parseLong(((PublicValue.TextValue) definition.values().get("startMillis")).value());
    long end = Long.parseLong(((PublicValue.TextValue) definition.values().get("endMillis")).value());
    long observed = System.currentTimeMillis();
    require(finished <= observed && started <= finished && (strict
        ? through != null && through >= end && progress.keySet().equals(Set.copyOf(snapshot.members()))
        : cutoff != null && cutoff >= end && cutoff <= observed), "OBSERVATION_SCOPE_MISMATCH");
    var session = new ManagedStageSession(runs, partitions, observations, owner, scope, graph,
        new Identity(parent.run().version()), members, Set.of(stream.sourceInstanceId()), Set.of(), null, null);
    try {
      var codec = new RuntimeJsonCodec();
      for (var stage : stages) {
        var head = stage.head();
        var frame = codec.read(stage.evidence().frame(), RuntimeCommit.class);
        require(codec.reference(frame).equals(head) && !frame.calculations().isEmpty(), "COMPUTE_HEAD_MISMATCH");
        var writer = writers.stream().filter(w -> w.origin().partition().equals(head.partition()))
            .findFirst().orElseThrow();
        var authority = new RuntimeCommit.Authority(head, writer.epoch(), writer.permit(),
            Map.of(new Identity("input"), stage.next()), writer.format(), null);
        var compute = StageProgress.Compute.from(authority, null, null, null, null);
        var calc = frame.calculations().get(0);
        var event = calc.triggerId() == null ? calc.sampleGroupId() : calc.triggerId();
        var context = new Context(graph, scope.run().value(), calc.key().value().value(),
            stream.sourceInstanceId().value(), compute.stageId(), event.value(), begin, end, observed);
        StageProgress.Source input = null;
        if ("source".equals(compute.stageId())) {
          var devices = new HashSet<>(snapshot.members());
          var lanes = new ArrayList<StageProgress.Lane>();
          for (var lane : sourceLanes) {
            var member = new Identity(lane.branch());
            require(devices.remove(member) && snapshot.bindings().get(member).deviceId().value().equals(lane.device())
                && lane.next() == nextOffset && lane.partition() == partition,
                "OBSERVATION_SCOPE_MISMATCH");
            if (strict) require(!lane.blocking() && Objects.equals(lane.progress(), progress.get(member)),
                "MARKER_RECEIPT_MISMATCH");
            if (strict || lane.branch().equals(context.objectId()))
              lanes.add(new StageProgress.Lane(lane.partition(), lane.device(), lane.next(), lane.firstReceivedAt(),
                  lane.progress(), lane.idle(), lane.blocking()));
          }
          require(devices.isEmpty(), "OBSERVATION_SCOPE_MISMATCH");
          input = new StageProgress.Source(stream.spaceId().value(), stream.sourceInstanceId().value(),
              stream.streamId().value(), stream.streamRevision().value(), stream.parserRevision().value(),
              context.objectId(), context.objectId(), strict ? RuntimeWindow.Policy.STRICT : RuntimeWindow.Policy.TIMELY,
              lanes, null);
        }
        var window = new StageProgress.Window(context, strict ? Branch.COMPLETE : Branch.TIMELY,
            State.FINAL, cutoff, through,
            Commit.COMMITTED, List.of());
        var timers = StageProgress.Timers.from(frame.pendingActions(), null, finished);
        session.record(host, authority, new StageProgress(window, input, compute, timers,
            null, List.of(), backup));
      }
      return session;
    } catch (RuntimeException failure) {
      session.close();
      throw failure;
    }
  }

  static ManagedStageSession record(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SourceObservation source, SamplingLifecycle.Ready ready,
      Scope scope, SamplingChannel.Start start,
      SamplingChannel.Result result, java.util.function.BooleanSupplier current) {
    var parent = ready.current().state();
    var tenant = parent.scope();
    var owner = new PointRunObservations.Scope(tenant.tenant(), tenant.org(), tenant.space(), tenant.service());
    var graph = new GraphRef(scope.space().value(), parent.graph(), parent.run().revision());
    var asset = ready.inputs().snapshot();
    var members = new HashSet<>(asset.content().members().keySet());
    members.add(asset.ref().groupId());
    require(asset.content().streams().size() == 1 && result.started() < result.observed()
        && result.observed() <= System.currentTimeMillis(), "OBSERVATION_SCOPE_MISMATCH");
    var stream = asset.content().streams().iterator().next().ref();
    var raw = source == null ? null : source.backup(tenant.space(), stream.sourceInstanceId().value());
    var backup = raw == null || !raw.query().workerId().equals(start.host().workerId())
        ? null : new StageProgress.Backup(raw, null);
    var version = new Identity(parent.run().version());
    var plan = SamplingPlan.compile(ready.command().plan());
    var archive = new SamplingArchive(asset, plan, start.storage(), result.nextOffset());
    var session = new ManagedStageSession(runs, partitions, observations, owner, scope, graph, version, members,
        Set.of(stream.sourceInstanceId()), archive.roles(), archive, archive);
    session.guard(current);
    try {
      var codec = new RuntimeJsonCodec();
      for (var stage : result.stages()) {
        var head = stage.head();
        if (head.commitSeq() == 0) continue;
        var evidence = stage.evidence();
        var frame = codec.read(evidence.frame(), RuntimeCommit.class);
        require(codec.reference(frame).equals(head), "COMPUTE_HEAD_MISMATCH");
        var writer = start.writers().stream().filter(w -> w.origin().partition().equals(head.partition()))
            .findFirst().orElseThrow();
        var authority = new RuntimeCommit.Authority(head, writer.epoch(), writer.permit(),
            Map.of(new Identity("input"), stage.next()), writer.format(), null);
        var compute = StageProgress.Compute.from(authority, null, null, null, null);
        var nodes = plan.nodes().stream().filter(n -> n.stageId().equals(compute.stageId())).toList();
        require(nodes.size() == 1 && frame.calculations().size() == 1, "OBSERVATION_SCOPE_MISMATCH");
        var node = nodes.get(0);
        var calc = frame.calculations().get(0);
        var event = calc.triggerId() == null ? calc.sampleGroupId() : calc.triggerId();
        var context = new Context(graph, scope.run().value(), calc.key().value().value(),
            stream.sourceInstanceId().value(), node.nodeId(), event.value(),
            result.started(), result.observed(), System.currentTimeMillis());
        var targets = new ArrayList<StageProgress.Destination>();
        var attempts = new ArrayList<Target>();
        Long scanned = null;
        if (evidence.target() != null) {
          require(node.writes().stream().anyMatch(write -> write.resourceId().equals(evidence.target())
              && write.bindingRevision().equals(evidence.revision())), "OBSERVATION_SCOPE_MISMATCH");
          scanned = evidence.scanned();
          targets.add(new StageProgress.Destination(evidence.target(), evidence.revision(),
              new StageProgress.Lag(evidence.backlog(), null, null), evidence.inFlight(),
              evidence.unknown(), evidence.confirmed()));
          var proof = new RuntimeCommit.Lookup(2, head, RuntimeCommit.Outcome.COMMITTED);
          for (var attempt : evidence.attempts())
            attempts.add(StageProgress.attempt(frame, proof, codec.read(attempt, RuntimeDelivery.class)));
        }

        // 只投影原设备的接管位置。组输出不代表每台设备都已到达，不能补齐未知读数。
        StageProgress.Source input = null;
        var links = asset.content().bindings().get(calc.key().value());
        if (links != null && node.role() == ExecutionPlan.Role.SOURCE) {
          var devices = new HashSet<String>();
          links.values().forEach(link -> devices.add(link.point().deviceId().value()));
          var lanes = new ArrayList<StageProgress.Lane>();
          for (var lane : result.lanes()) {
            if (!lane.branch().equals(context.objectId())) continue;
            require(devices.remove(lane.device()) && lane.next() == result.nextOffset()
                && lane.partition() == start.storage().sourcePartition(), "OBSERVATION_SCOPE_MISMATCH");
            lanes.add(new StageProgress.Lane(lane.partition(), lane.device(), lane.next(), lane.firstReceivedAt(),
                lane.progress(), lane.idle(), lane.blocking()));
          }
          require(devices.isEmpty(), "OBSERVATION_SCOPE_MISMATCH");
          input = new StageProgress.Source(stream.spaceId().value(), stream.sourceInstanceId().value(),
              stream.streamId().value(), stream.streamRevision().value(), stream.parserRevision().value(),
              context.objectId(), context.objectId(), RuntimeWindow.Policy.TIMELY, lanes, null);
        }
        // 没有独立取证的积压、持久检查点和耗时留空，不能用帧数换算。
        var window = archive.pin(context, calc, evidence.detail(), attempts,
            () -> runs.requireCurrent(scope, start.host(), authority));
        if (window == null) window = new StageProgress.Window(context, Branch.TIMELY, State.FINAL,
            result.observed(), null, Commit.COMMITTED, attempts);
        var projection = scanned == null ? null : new StageProgress.Projection(null, null, scanned);
        var timers = StageProgress.Timers.from(frame.pendingActions(), null, result.observed());
        session.record(start.host(), authority, new StageProgress(window, input, compute, timers,
            projection, targets, backup));
      }
      return session;
    } catch (RuntimeException failure) {
      session.close();
      throw failure;
    }
  }
}
