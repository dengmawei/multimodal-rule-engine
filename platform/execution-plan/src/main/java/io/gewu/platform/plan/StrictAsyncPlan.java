package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 首批只读查询的冻结边界。单独阶段保存原 Unit 的公共续体，包摘要固定物理执行器与 schema。 */
public final class StrictAsyncPlan {
  public static final String STRICT = "STRICT_ASYNC_V1";
  public static final String EXECUTOR = "PACKAGE_ASYNC_EXECUTOR_V1";
  public static final Identity PROVIDER = new Identity("device-area");
  private static final Set<String> OPERATOR = Set.of(STRICT,EXECUTOR,"KEYED_STATE_V1","PORT_DISCOVERY_V1","EVENT_TIME_TIMER_V1");
  private StrictAsyncPlan() {}

  public static boolean uses(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(n -> n.resolved().requiredCapabilities().contains(EXECUTOR));
  }

  public static PackageDigest providerDigest(PublicValue.ObjectValue description) {
    return PlanningFingerprint.of("strict-async-provider-v1",description);
  }

  public static SampleRound.Route verify(ExecutionPlan plan) {
    var route = SampleRound.Route.from(plan);
    require(plan.nodes().size() == 3 && route.keyed() && route.stage().nodeIds().size() == 1);
    for (var n : plan.nodes()) {
      var r = n.resolved();
      var req = r.requirements();
      require(req.time().domain() == EventContract.TimeDomain.EVENT_TIME && !req.time().boundedEndRequired()
          && "event-time".equals(req.time().profile().value()) && "append".equals(req.publicationProfile().value())
          && (n.role() == ExecutionPlan.Role.SINK ? "unordered" : "ordered").equals(req.orderingProfile().value())
          && Set.of(EventContract.ChangeMode.APPEND).containsAll(req.outputChanges()));
      if (n.role() == ExecutionPlan.Role.OPERATOR) {
        var key = req.partition().keySemantics();
        require(req.asyncMode() == NodeRequirements.AsyncMode.STRICT && key != null && "device".equals(key.kind())
            && List.of("entityKey").equals(key.fields()) && "device-key".equals(key.encoding().value())
            && r.requiredCapabilities().containsAll(Set.of(STRICT,EXECUTOR)) && OPERATOR.containsAll(r.requiredCapabilities())
            && n.resourceSnapshots().keySet().equals(Set.of(PROVIDER)) && r.stateDescriptors().size() <= 16);
        var operation = r.asyncOperation();
        require(operation != null && operation.packageDigest().equals(r.packageDigest()) && r.codecs().isEmpty()
            && operation.declaration().id().equals(PROVIDER.value())
            && operation.declaration().effectMode().equals("READ_ONLY")
            && operation.declaration().requestedCapabilities().equals(Set.of("resource.dimension.read")));
        r.stateDescriptors().forEach(SampleState::requireDescriptor);
        var resource = n.resourceSnapshots().get(PROVIDER);
        require(PROVIDER.equals(resource.resourceId()) && resource.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
            && resource.permittedActions().equals(Set.of("read"))
            && resource.description().values().keySet().equals(Set.of("dimensionRevision"))
            && resource.description().values().get("dimensionRevision") instanceof PublicValue.TextValue rev
            && rev.value().matches("[A-Za-z0-9_-]{1,96}")
            && resource.contentDigest().equals(providerDigest(resource.description()))
            && r.fixedDependencies().equals(Map.of(PROVIDER,resource.contentDigest())));
      } else {
        require(req.asyncMode() == NodeRequirements.AsyncMode.NONE && req.partition().keyDomain() == null
            && r.asyncOperation() == null && r.codecs().isEmpty()
            && r.stateDescriptors().isEmpty() && r.fixedDependencies().isEmpty() && n.resourceSnapshots().isEmpty()
            && Set.of("PORT_DISCOVERY_V1").containsAll(r.requiredCapabilities()));
      }
    }
    return route;
  }

  public static SampleRound.Route verifyHost(ExecutionPlan plan, SamplePlanAdmission.Profile profile) {
    var route = verify(plan);
    for (var n : plan.nodes()) {
      var req = n.resolved().requirements();
      require(profile.timeProfiles().contains(req.time().profile()) && profile.orderingProfiles().contains(req.orderingProfile())
          && profile.publicationProfiles().contains(req.publicationProfile()) && profile.resourceClasses().contains(req.resourceClass()));
      if (n.role() == ExecutionPlan.Role.SOURCE) require(profile.finiteSources().contains(n.connector()));
      if (n.role() == ExecutionPlan.Role.SINK) require(profile.captureSinks().contains(n.connector()));
    }
    return route;
  }

  public static boolean supportsPackage(Manifest manifest) {
    return ManifestCapabilityRegistry.stages().keySet().containsAll(manifest.requiredCapabilities())
        && OPERATOR.containsAll(ManifestCapabilityRegistry.deploymentRequirements(manifest));
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("STRICT_ASYNC_PLAN_UNSUPPORTED");
  }
}
