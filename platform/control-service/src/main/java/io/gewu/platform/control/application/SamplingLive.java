package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.Scope;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.json.WorkbenchMessages.Context;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static io.gewu.platform.control.application.PointRunObservations.missing;

/** 只读已获准的原派发，不读取外部主题，不接管位置。临时索引随同步接管结束撤下。 */
final class SamplingLive {
  private SamplingLive() {}

  static StageObservations.Registration track(PointRunObservations observations, SamplingLifecycle.Ready ready,
      Scope scope, SamplingChannel.Start start, PartitionAuthority partitions, WorkerPreparationAuthority worker,
      BooleanSupplier current) {
    var state = ready.current().state();
    var tenant = state.scope();
    var owner = new PointRunObservations.Scope(tenant.tenant(), tenant.org(), tenant.space(), tenant.service());
    var graph = new GraphRef(scope.space().value(), state.graph(), state.run().revision());
    var plan = SamplingPlan.compile(ready.command().plan());
    var asset = ready.inputs().snapshot();
    var registration = observations.stages().track(owner, graph, scope.run().value(), state.run().version(),
        Set.of(), null);
    registration.guard(current);
    registration.pending(() -> {
      var reading = worker.observe(start);
      if (!start.digest().equals(reading.request()) || reading.observed() >= start.until()
          || reading.started() <= 0 || reading.started() >= reading.observed()
          || reading.pending().size() > start.writers().size()) throw missing();
      var seen = new HashSet<RuntimeCommit.Partition>();
      var points = new ArrayList<StageProgress>();
      for (var row : reading.pending()) {
        var id = row.head().partition();
        var member = new Identity(row.object());
        if (!seen.add(id) || row.items() <= 0 || asset.content().streams().size() != 1
            || !asset.content().members().containsKey(member) && !asset.ref().groupId().equals(member)) throw missing();
        var writer = start.writers().stream().filter(w -> w.origin().partition().equals(id))
            .findFirst().orElseThrow(PointRunObservations::missing);
        var nodes = plan.nodes().stream().filter(n -> n.stageId().equals(id.stageId().value())).toList();
        if (nodes.size() != 1) throw missing();

        // 查询与提交并行，已变化的头不混用，下一次查询重新读取。
        var proof = partitions.latest(scope, start.host(), writer.authority()).orElse(null);
        if (proof == null ? !row.head().equals(writer.origin()) || row.next() != 0
            : proof.outcome() != RuntimeCommit.Outcome.COMMITTED || !proof.candidate().equals(row.head())
                || !proof.afterPositions().equals(Map.of("input", row.next()))) continue;
        var authority = new RuntimeCommit.Authority(row.head(), writer.epoch(), writer.permit(),
            Map.of(new Identity("input"), row.next()), writer.format(), null);
        var node = nodes.get(0);
        var lag = new StageProgress.Lag(row.items(), null, row.oldestMillis());
        boolean delivery = row.target() != null;
        var destinations = new ArrayList<StageProgress.Destination>();
        if (delivery) {
          if (node.role() != ExecutionPlan.Role.SINK || writer.deliveryEpoch() <= 0
              || node.writes().stream().noneMatch(w -> row.target().equals(w.resourceId())
                  && row.revision().equals(w.bindingRevision()))) throw missing();
          partitions.checkDelivery(scope, start.host(), authority, start.deliveryEpoch(writer), start.binding(writer));
          destinations.add(new StageProgress.Destination(row.target(), row.revision(), lag,
              row.inFlight(), row.unknown(), row.confirmed()));
        }

        var compute = StageProgress.Compute.from(authority, delivery ? null : lag, null, null, null);
        var stream = asset.content().streams().iterator().next().ref();
        long at = reading.observed();
        var context = new Context(graph, scope.run().value(), row.object(), stream.sourceInstanceId().value(),
            node.nodeId(), row.trigger(), reading.started(), at, at);
        var window = new StageProgress.Window(context, Branch.TIMELY, delivery ? State.FINAL : State.WAITING,
            at, null, delivery ? Commit.COMMITTED : Commit.NOT_OBSERVED, List.of());
        points.add(new StageProgress(window, null, compute, null, null, destinations, null));
      }
      return points;
    });
    return registration;
  }
}
