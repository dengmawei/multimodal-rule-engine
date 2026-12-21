package io.gewu.platform.control.application;

import io.gewu.platform.asset.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.servicehttp.ParallelReads;
import java.util.*;
import java.util.function.Supplier;

/** 只有发布时要求当前成员一致。启动和运行复核的是原计划的精确依赖与当下权限。 */
public final class PointProtection {
  private final HttpRunPreparationAuthority authority;
  private final AssetCatalog catalog;
  private final AssetManagement assets;
  private final RunStartCoordinator coordinator;
  private final Supplier<String> grant;
  private final ParallelReads checks;

  public PointProtection(HttpRunPreparationAuthority authority, AssetCatalog catalog, AssetManagement assets,
                         RunStartCoordinator coordinator, Supplier<String> grant, ParallelReads checks) {
    this.authority = authority;
    this.catalog = catalog;
    this.assets = assets;
    this.coordinator = coordinator;
    this.grant = grant;
    this.checks = checks;
  }

  Actor authorize(String bearer, String space) {
    var actor = authority.authorize(bearer, space);
    if (!space.equals(actor.spaceId()) || actor.validUntilMillis() <= System.currentTimeMillis()) {
      throw new RunStartException("SCOPE_DENIED", 403);
    }
    return actor;
  }

  Material publish(String bearer, Actor actor, Intent intent) {
    String graph = intent.graphId();
    String space = actor.spaceId();
    var command = new Command(intent.requestId(), graph, graph, intent.graphRevision(), intent.planFingerprint());
    var frozen = authority.plan(bearer, actor, command);
    Spec.from(command, frozen);
    var plan = ExecutionPlanCodec.read(frozen);
    var scope = PointAdmission.scope(plan, space);
    var snapshot = assets.read(authority.authorizeAssets(bearer, space), scope.reference());
    var owner = "release-" + UUID.randomUUID();
    var version = run(Scope.of(actor), owner, graph, frozen, snapshot).running().version();

    return new Material(owner, actor.actorId(), graph, intent.graphRevision(), intent.planFingerprint(),
        frozen.digest().value(), frozen.payload(), new AssetBindingSnapshotJsonCodec().write(snapshot), version.value());
  }

  static PointRunObservations.Run run(Scope scope, String owner, String graph, ExecutionPlanCodec.Frozen frozen,
                                      AssetBindingSnapshot snapshot) {
    var location = new PointRunObservations.Scope(scope.tenant(), scope.org(), scope.space(), scope.service());
    return PointRunObservations.Run.from(location, owner, graph, new Identity(graph), frozen, snapshot);
  }

  PointAdmission.Decision drift(String bearer, Scope scope, Material material) {
    var access = authority.authorizeAssets(bearer, scope.space());
    var plan = PointAdmission.scope(ExecutionPlanCodec.read(material.frozen()), scope.space());
    var diff = assets.compareCurrent(access, plan.reference()).difference();
    return plan.compare(diff.members(), diff.missing(), diff.bindingChanges());
  }

  private static AssetCatalog.Holder holder(Scope scope, Material material) {
    return new AssetCatalog.Holder(new Identity(scope.space()), new Identity(material.owner()));
  }

  void acquire(String bearer, Scope scope, Material material) {
    var ref = material.ref(scope.space());
    var access = authority.authorizeAssets(bearer, scope.space());
    catalog.retain(access.scope(ref), ref, holder(scope, material));

    var row = material.row(scope);
    for (var reference : material.references()) authority.acquire(bearer, row, reference);
  }

  void release(Scope scope, Material material) {
    var row = material.row(scope);
    for (var reference : material.references()) authority.close(row, reference);
    catalog.release(material.ref(scope.space()), holder(scope, material));
  }

  enum Check { PUBLISH, START, ACTIVE }

  WorkerPreparation.IdentityProof check(String bearer, Actor actor, Material material, Check check) {
    var scope = Scope.of(actor);
    boolean publish = check == Check.PUBLISH;
    var command = material.command();
    var frozen = material.frozen();
    Runnable plan = () -> {
      var current = publish ? authority.plan(bearer, actor, command)
          : authority.published(bearer, actor, command, check == Check.ACTIVE);
      if (!frozen.equals(current)) throw new RunStartException("GRAPH_PLAN_CHANGED", 409);
    };
    AssetManagement.Access access;
    if (check == Check.ACTIVE) {
      // 调用者已复核当前身份。图用途与本实例持有的资产、运行包分别查权威端，全部成功才检查 Worker。
      access = checks.verified(plan, () -> checkReferences(bearer, scope, material));
    } else {
      plan.run();
      access = checkReferences(bearer, scope, material);
    }
    if (publish) {
      var difference = drift(bearer, scope, material);
      if (difference != null) throw new RunStartException(difference.code(), 409);
    }

    var host = coordinator.pointHost();
    var selection = PointAdmission.scope(ExecutionPlanCodec.read(frozen), scope.space());
    // 已运行的分区不重复申请新槽位。开始和恢复则必须有可用容量。
    var phase = check == Check.START
        ? PointAdmission.Phase.START : PointAdmission.Phase.PUBLISH;
    var decision = selection.check(phase, host, grant.get());
    if (!Set.of("STARTABLE", "PUBLISHABLE").contains(decision.code())) {
      throw new RunStartException(decision.code(), decision.code().equals("SCOPE_DENIED") ? 403 : 409);
    }
    access.check(false);
    return host.identity();
  }

  private AssetManagement.Access checkReferences(String bearer, Scope scope, Material material) {
    var access = authority.authorizeAssets(bearer, scope.space());
    var ref = material.ref(scope.space());
    catalog.held(access.scope(ref), ref, holder(scope, material));
    var row = material.row(scope);
    for (var reference : material.references()) {
      if (!authority.acquired(row, reference)) throw new RunStartException("RUN_PACKAGE_REFERENCE_INACTIVE", 409);
    }
    return access;
  }
}
