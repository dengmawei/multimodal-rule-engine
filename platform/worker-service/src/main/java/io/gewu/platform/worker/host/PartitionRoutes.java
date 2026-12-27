package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.LogicalPartitionPlan;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionBatch.StageInput;
import java.util.*;

/** 共享入口与执行池使用同一份发布路由。版本内不按到达顺序、负载或写权代次重新分键。 */
public final class PartitionRoutes implements PartitionScheduler.Routing {
  public record Scope(Identity space, Identity run, Identity version) {
    public Scope { List.of(space, run, version); }
    public static Scope of(Partition id) { return new Scope(id.spaceId(), id.runScope(), id.version()); }
  }

  private final Map<Scope, LogicalPartitionPlan> plans;
  private final Map<Scope, Map<Identity, Identity>> domains = new HashMap<>();

  public PartitionRoutes(Map<Scope, LogicalPartitionPlan> plans) {
    this.plans = Map.copyOf(plans);
    this.plans.forEach((scope, plan) -> {
      var stages = new HashMap<Identity, Identity>();
      for (var stage : plan.request().stages()) stages.put(stage.stageId(), stage.partition().keyDomain());
      domains.put(scope, stages);
    });
  }

  public LogicalPartitionPlan plan(Scope scope) {
    var plan = plans.get(scope);
    if (plan == null) throw new IllegalArgumentException("WORKER_PLAN_MISSING");
    return plan;
  }

  private BusinessKey key(Scope scope, Identity stage, Identity value) {
    var domain = domains.getOrDefault(scope, Map.of()).get(stage);
    if (domain == null) throw new IllegalArgumentException("WORKER_STAGE_MISSING");
    return new BusinessKey(domain, value);
  }

  @Override public Identity partition(Identity space, Identity run, Identity version, Identity stage, Identity value) {
    var scope = new Scope(space, run, version);
    return plan(scope).partition(stage, key(scope, stage, value));
  }

  /** 从完整链接推导目标应接管的上游，禁止只按本机可见的来源注册。 */
  public Set<Partition> sources(Partition target) {
    var scope = Scope.of(target);
    var plan = plan(scope);
    var result = new HashSet<Partition>();
    for (var edge : plan.request().exchanges()) {
      if (!edge.toStage().equals(target.stageId())) continue;
      var links = new HashMap<Identity, Identity>();
      edge.links().forEach(link -> links.put(link.source(), link.destination()));
      var stage = plan.request().stages().stream()
          .filter(s -> s.stageId().equals(edge.fromStage())).findFirst().orElseThrow();
      for (var member : stage.members()) {
        var destination = links.getOrDefault(member.key(), member.key());
        if (!target.partitionId().equals(plan.partition(target.stageId(), key(scope, target.stageId(), destination))))
          continue;
        var source = plan.partition(stage.stageId(), key(scope, stage.stageId(), member.key()));
        result.add(new Partition(scope.space(), scope.run(), scope.version(), stage.stageId(), source));
      }
    }
    return Set.copyOf(result);
  }

  /** 一个计算步可有多个端口。交接序号按整批展开，计算下标始终指向原步。 */
  public record Route(BusinessKey original, Identity trigger, Handoff handoff, StageInput message) {}

  @Override public void requireRoutes(PartitionBatch batch) { routes(batch); }

  public List<Route> routes(PartitionBatch batch) {
    var id = batch.writer().partition();
    var scope = Scope.of(id);
    var plan = plan(scope);
    var source = new RuntimeCommit.Partition(scope.space(), scope.run(), scope.version(),
        id.stageId(), id.partitionId());
    var steps = new ArrayList<Calculation>();
    var result = new ArrayList<Route>();
    for (var step : batch.steps()) {
      var key = key(scope, id.stageId(), step.trigger().groupId());
      if (!plan.partition(id.stageId(), key).equals(id.partitionId()))
        throw new IllegalArgumentException("PARTITION_OWNER_MISMATCH");
      var trigger = step.trigger().triggerId();
      steps.add(new Calculation(key, null, trigger, List.of()));

      for (var message : step.downstream()) {
        var digest = PackageDigest.ofBytes(PartitionUpdate.decode(message.payload()));
        var route = plan.handoff(source, steps, steps.size() - 1, message.stage(), digest);
        if (!route.destinationPartition().equals(message.partition()))
          throw new IllegalArgumentException("HANDOFF_ROUTE_CONFLICT");
        result.add(new Route(key, trigger, route, message));
      }
    }
    return List.copyOf(result);
  }
}
