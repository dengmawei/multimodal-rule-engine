package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.workbench.graph.domain.GraphPackageBinding;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 当前保存意图携带完整计划，CAS 提交时与分析及图修订一起固化。浏览器仅接收原投影。 */
final class GraphPlanStorage {
  private static final String EXECUTION = "execution";

  private GraphPlanStorage() {}

  static ObjectNode store(Object view,ExecutionPlan plan) {
    var document = (ObjectNode)GraphDocuments.read(GraphDocuments.write(view));
    if (plan != null) {
      ExecutionPlanCodec.Frozen frozen;
      try {
        frozen = ExecutionPlanCodec.freeze(plan);
      } catch (IllegalArgumentException invalid) {
        if ("PLAN_PAYLOAD_LIMIT".equals(invalid.getMessage())) throw new GraphException("GRAPH_SNAPSHOT_LIMIT",413);
        throw new GraphException("GRAPH_STORED_PLAN_INVALID",502);
      }
      var execution = document.putObject(EXECUTION);
      execution.put("payloadDigest",frozen.digest().value());
      execution.put("payload",frozen.payload());
    }
    return document;
  }

  static JsonNode view(String json) {
    var document = GraphDocuments.read(json);
    if (document instanceof ObjectNode object) {
      object.remove(EXECUTION);
      object.remove("scenarioTrialFingerprint");
      object.remove("alarmTrialFingerprint");
      object.remove("alarmPublicationFingerprint");
      object.remove("meterTrialFingerprint");
      object.remove("meterPublicationFingerprint");
      // 功率发布依据仅供工作台复核原修订，不能交给画布充当本次预检或试算证明。
      object.remove("powerPublicationFingerprint");
      object.remove("powerTrialFingerprint");
      object.remove("templateSource");
    }
    return document;
  }

  static ExecutionPlan plan(String analysis) {
    var value = stored(analysis);
    return value == null ? null : value.plan();
  }

  record Stored(ExecutionPlan plan, ExecutionPlanCodec.Frozen frozen) {}

  static Stored stored(String analysis) {
    try {
      var report = GraphDocuments.read(analysis);
      var stored = report.get(EXECUTION);
      if (stored == null) return null; // 历史 UI 摘要没有完整计划，需要按当前图重新显式保存。
      GraphDocuments.exact(stored,"payloadDigest","payload");
      var frozen = ExecutionPlanCodec.fromStored(new PackageDigest(GraphDocuments.string(stored,"payloadDigest")),
          GraphDocuments.string(stored,"payload"));
      var plan = ExecutionPlanCodec.read(frozen);
      if (!"VALID".equals(report.path("status").asText())
          || !plan.planFingerprint().value().equals(report.path("plan").path("planFingerprint").asText()))
        throw new IllegalArgumentException("plan projection does not identify payload");
      return new Stored(plan, frozen);
    } catch (RuntimeException invalid) {
      throw new GraphException("GRAPH_STORED_PLAN_INVALID",502);
    }
  }

  static Map<String,String> attempts(ExecutionPlan plan) {
    var expected = new HashMap<String,String>();
    for (var node : plan.nodes()) {
      var resolved = node.resolved();
      var binding = new GraphPackageBinding(resolved.packageDigest().value(),resolved.operatorType(),
          Long.parseLong(node.catalogGeneration().value()));
      String attempt = node.validationAttempt().value();
      var previous = expected.putIfAbsent(binding.key(),attempt);
      if (previous != null && !previous.equals(attempt))
        throw new GraphException("GRAPH_PLAN_MULTIPLE_PACKAGE_ATTEMPTS",409);
    }
    return Map.copyOf(expected);
  }
}
