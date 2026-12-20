package io.gewu.platform.control.application;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.PointAdmission.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** 仅在工作台已按当前身份核对完整计划后调用。资产与 Worker 分别掌握当前绑定和可用槽位。 */
public final class PointAdmissionService {
  private final BiFunction<String, String, AssetManagement.Access> authorize;
  private final AssetManagement assets;
  private final String space;
  private final Supplier<String> grant;

  public PointAdmissionService(BiFunction<String, String, AssetManagement.Access> authorize,
      AssetManagement assets, String space, Supplier<String> grant) {
    this.authorize = authorize;
    this.assets = assets;
    this.space = space;
    this.grant = grant;
  }

  public Decision check(String bearer, Actor actor, ExecutionPlan plan, Phase phase, Supplier<Host> worker) {
    if (!space.equals(actor.spaceId())) throw new RunStartException("SCOPE_DENIED", 403);
    var access = authorize.apply(bearer, space);
    try {
      access.check(false);
      var scope = PointAdmission.scope(plan, space);
      var current = assets.compareCurrent(access, scope.reference()).difference();
      var drift = scope.compare(current.members(), current.missing(), current.bindingChanges());

      var result = drift != null ? drift : scope.check(phase, worker.get(), grant.get());
      access.check(false);
      if (actor.validUntilMillis() <= System.currentTimeMillis()) throw new RunStartException("SCOPE_DENIED", 403);
      return result;
    } catch (SecurityException forbidden) {
      throw new RunStartException("SCOPE_DENIED", 403);
    } catch (IllegalArgumentException invalid) {
      throw new RunStartException("PLAN_MISMATCH", 409);
    }
  }
}
