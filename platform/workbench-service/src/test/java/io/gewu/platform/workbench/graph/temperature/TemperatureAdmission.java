package io.gewu.platform.workbench.graph.temperature;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.WireException;
import io.gewu.platform.plan.ExecutionPlan;
import java.util.*;
import java.util.stream.Collectors;

/** 离线准入对照表。两次判定各自使用当次宿主证据，没有签发引用或启动 Worker 的能力。 */
final class TemperatureAdmission {
  private TemperatureAdmission() {}

  enum Phase { PUBLISH, START }
  record Decision(String code, boolean trafficWarning) {}
  record Receipt(String version, String operatorType, int sdkMajor, String digest, PackageState state,
      long generation, String validationAttempt) {}
  record Host(String spaceId, Set<String> readGroups, Set<String> readStreams, Map<String, String> writeTargets,
      Set<String> usePackages, Set<String> capabilities, boolean capacityAvailable, boolean trafficKnown,
      Map<String, Receipt> catalog) {}

  static Decision decide(Phase phase, TemperaturePlan draft, ExecutionPlan plan, Host host, String snapshot)
      throws InterruptedException {
    var scope = new AssetBindingSnapshot.ReadScope(new Identity(host.spaceId()),
        host.readGroups().stream().map(Identity::new).collect(Collectors.toSet()));
    var input = draft.nodes().get("input").config();
    var targets = draft.nodes().get("output").config().get("targets");
    if (!scope.permits(draft.snapshotRef()) || !host.readStreams().contains(input.get("streamId").stringValue())
        || draft.nodes().values().stream().anyMatch(n -> !host.usePackages().contains(n.packageId()))) {
      return reject("SCOPE_DENIED");
    }
    for (var target : targets) {
      var revision = host.writeTargets().get(target.get("id").stringValue());
      if (revision == null || !revision.equals(target.get("bindingRevision").stringValue())) return reject("SCOPE_DENIED");
    }

    // 发布和启动都核对当前目录。旧验证尝试、同名新版和已禁用包均不能替代冻结回执。
    for (var locked : draft.nodes().values()) {
      var receipt = host.catalog().get(locked.packageId());
      if (receipt == null || receipt.state() != PackageState.AVAILABLE
          || !locked.packageVersion().equals(receipt.version()) || !locked.operatorType().equals(receipt.operatorType())
          || !locked.digest().equals(receipt.digest()) || locked.generation() != receipt.generation()
          || !locked.validationAttempt().equals(receipt.validationAttempt())) return reject("PACKAGE_MISMATCH");
      if (locked.sdkMajor() != receipt.sdkMajor()) return reject("SDK_MISMATCH");
      try {
        new Manifest.Compatibility(receipt.sdkMajor(), 1, 17, "wp01-candidate-1");
      } catch (IllegalArgumentException unsupported) {
        return reject("SDK_MISMATCH");
      }
    }

    try {
      var frozen = new AssetBindingSnapshotJsonCodec().read(snapshot, draft.snapshotRef(), scope);
      var members = frozen.members().stream().map(Identity::value).toList();
      if (!TemperaturePlan.JSON.valueToTree(members).equals(draft.nodes().get("associate").config().get("members"))) {
        return reject("MEMBERS_CHANGED");
      }
    } catch (WireException invalid) {
      return reject(invalid.diagnostic().code());
    }

    if (!TemperaturePlan.differences(draft.compile(), plan).isEmpty()) return reject("PLAN_MISMATCH");
    for (var node : plan.nodes()) {
      var required = node.resolved().requiredCapabilities();
      if (!CapabilityNegotiator.negotiate(required, Map.of(), host.capabilities()).accepted()) {
        return reject("CAPABILITY_MISSING");
      }
    }

    // 流量估计只影响提示。当前空位在启动时评估，不反写已经冻结的业务计划。
    if (phase == Phase.START && !host.capacityAvailable()) return reject("WAITING_CAPACITY");
    return new Decision(phase == Phase.PUBLISH ? "PUBLISHABLE" : "STARTABLE", !host.trafficKnown());
  }

  private static Decision reject(String code) {
    return new Decision(code, false);
  }
}
