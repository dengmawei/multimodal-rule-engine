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

/** 记录有界实时采样这一轮的真实观察区间。没有窗口聚合原件，不开放窗口取数和转试算。 */
final class SamplingProgress {
  private SamplingProgress() {}

  static ManagedStageSession record(ManagedRunLifecycle runs, PartitionAuthority partitions,
      PointRunObservations observations, SamplingLifecycle.Ready ready, Scope scope, SamplingChannel.Start start,
      SamplingChannel.Result result) {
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
    var version = new Identity(parent.run().version());
    var session = new ManagedStageSession(runs, partitions, observations, owner, scope, graph, version, members,
        Set.of(stream.sourceInstanceId()), Set.of(), null, null);
    try {
      var plan = SamplingPlan.compile(ready.command().plan());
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
            result.started(), result.observed(), result.observed());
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
          for (var raw : evidence.attempts())
            attempts.add(StageProgress.attempt(frame, proof, codec.read(raw, RuntimeDelivery.class)));
        }

        // 没有独立取证的积压、持久检查点、原始备份和耗时留空，不能用帧数换算。
        var window = new StageProgress.Window(context, Branch.TIMELY, State.FINAL, result.observed(), null,
            Commit.COMMITTED, attempts);
        var projection = scanned == null ? null : new StageProgress.Projection(null, null, scanned);
        var timers = StageProgress.Timers.from(frame.pendingActions(), null, result.observed());
        session.record(start.host(), authority, new StageProgress(window, null, compute, timers,
            projection, targets, null));
      }
      return session;
    } catch (RuntimeException failure) {
      session.close();
      throw failure;
    }
  }
}
