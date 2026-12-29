package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.Connector;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;

/**
 * 来源宿主按当前身份、完整输入摘要和机组修订选择已安装的窗口来源。
 * 只返回可保存的公开配置，凭据和适配器参数仍归宿主。缺席表示只支持编辑，失权必须显式拒绝。
 */
@FunctionalInterface
public interface ScenarioWindowSource {
  Optional<Approval> resolve(String bearer, Identity space, Identity group, Revision groupRevision,
                             PackageDigest bindingDigest) throws InterruptedException;

  /** 窗口试算宿主不自动获得严格告警的来源权。 */
  default Optional<Approval> alarm(String bearer, Identity space, Identity group, Revision groupRevision,
                                   PackageDigest bindingDigest) throws InterruptedException {
    return Optional.empty();
  }

  default Optional<Approval> meter(String bearer, Identity space, Identity group, Revision groupRevision,
                                   PackageDigest bindingDigest) throws InterruptedException {
    return Optional.empty();
  }

  default Optional<Approval> power(String bearer, Identity space, Identity group, Revision groupRevision,
                                   PackageDigest bindingDigest) throws InterruptedException {
    return Optional.empty();
  }

  record PowerPolicy(io.gewu.platform.plan.PowerSource.Evidence evidence, long validForMillis,
                     GraphPackageBinding integral) {}

  record Approval(GraphPackageBinding binding, String configJson, Connector connector,
                  AssetBindingSnapshot.SnapshotRef snapshot,
                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                  PowerPolicy power) {
    public Approval(GraphPackageBinding binding, String configJson, Connector connector,
                    AssetBindingSnapshot.SnapshotRef snapshot) {
      this(binding, configJson, connector, snapshot, null);
    }
    public Approval {
      Objects.requireNonNull(binding);
      configJson = new ConfigurationJsonCodec().canonicalize(configJson).json();
      Objects.requireNonNull(connector);
      Objects.requireNonNull(snapshot);
    }

    boolean matches(LogicalGraph.Node node) {
      return binding.equals(node.packageBinding()) && configJson.equals(node.configJson());
    }
  }

  /** 仅在单次准入中比对目录原件与当前授权下的重新解析。通过后仍须查证图用途、分区和正式编译。 */
  final class Checked {
    private final Approval source;
    private final GraphSemanticAnalyzer.Result current;

    public final BindingSnapshot snapshot;
    public final Map<String, io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient.Receipt> receipts;

    public Connector connector() { return source.connector(); }

    Checked(Approval source, GraphSemanticAnalyzer.Result current, ScenarioPlanning.Capture capture) {
      snapshot = Objects.requireNonNull(capture.snapshot);
      receipts = Map.copyOf(capture.receipts);
      this.source = source;
      this.current = current;
    }

    public void verify(ExecutionPlan execution, BindingSnapshot binding) {
      if (!snapshot.equals(binding) || !source.snapshot().equals(binding.ref())
          || (source.power() != null) != (binding instanceof MultiRoleSnapshot))
        throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
      if (execution.nodes().size() != current.nodes().size())
        throw new GraphException("SCENARIO_TRIAL_PLAN_CHANGED", 409);
      for (var node : execution.nodes()) {
        var name = node.resolved().nodeId().value();
        var proof = current.discovered().get(name);
        if (proof == null || !node.resolved().equals(current.nodes().get(name))
            || !proof.resourceContextFingerprint().equals(node.resourceContextFingerprint())
            || !proof.validationAttempt().equals(node.validationAttempt())
            || !Objects.equals("source".equals(name) ? source.connector() : null, node.connector()))
          throw new GraphException("SCENARIO_TRIAL_PLAN_CHANGED", 409);
      }
    }
  }
}
