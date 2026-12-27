package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.*;
import java.util.*;

/** 及时窗口的独立存储规则。冻结固定的三阶段与审计端口，不复用旧采样的类型白名单或执行许可。 */
public final class EventPlan {
  private EventPlan() {}

  private static final Identity RULE = new Identity("managed-window-timely-v1");
  private static final List<String> IDS = List.of("source", "window", "equal");
  private static final List<String> TYPES = List.of("gewu.industrial.window-reading",
      "gewu.industrial.window-statistics", "gewu.industrial.same-window");

  public static boolean uses(ExecutionPlan plan) {
    return RULE.equals(plan.rules());
  }

  public static ExecutionPlan window(PackageDigest graphFingerprint, List<NodeSpec> nodes) {
    if (nodes.size() != IDS.size()) throw new IllegalArgumentException("WINDOW_CHAIN_REQUIRED");
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var in = new Identity("in");
    var out = new Identity("out");
    for (int i = 0; i < IDS.size(); i++) {
      var spec = nodes.get(i);
      var node = spec.resolved();
      var id = node.nodeId();
      if (!id.value().equals(IDS.get(i)) || !node.operatorType().equals(TYPES.get(i))
          || spec.role() != (i == 0 ? Role.SOURCE : Role.OPERATOR)
          || (i == 0) != (spec.connector() != null)
          || (i == 2 ? spec.resourceSnapshots().size() != 1 : !spec.resourceSnapshots().isEmpty())
          || i > 0 && !new TextValue("TIMELY").equals(node.canonicalConfig().value().values().get("policy")))
        throw new IllegalArgumentException("WINDOW_CHAIN_REQUIRED");

      var inputs = new ArrayList<PortMapping>();
      var outputs = new ArrayList<PortMapping>();
      if (i > 0) {
        var previous = nodes.get(i - 1).resolved();
        var edgeId = new Identity(id.value() + ".in");
        var from = new PortRef(previous.nodeId(), out);
        var to = new PortRef(id, in);
        var edge = new EdgeSpec(edgeId, from, to, previous.outputContracts().get(out.value()));
        inputs.add(new PortMapping(in, to, edgeId));
        exchanges.add(new ExchangeSpec(edgeId, edge, previous.nodeId(), id, out, in,
            i == 2 ? Mode.KEY_BY : Mode.FORWARD, node.requirements().partition(), node.requirements().orderingProfile()));
      }
      if (i < 2) outputs.add(new PortMapping(out, new PortRef(id, out), new Identity(IDS.get(i + 1) + ".in")));
      stages.add(new StageSpec(id, List.of(id), spec.role(), node.requirements(), inputs, outputs, List.of()));
    }
    var terminals = List.of(new TerminalSpec(new PortRef(new Identity("equal"), out), TerminalMode.DISCARD_AUDITED));
    // 只序列化契约和 SDK 公共值。固定端口、换键、阶段与审计终点由该规则版本唯一确定。
    var basis = PlanningFingerprint.of("event-inputs-v1", nodes.stream().map(spec ->
        List.of(spec.resolved(), spec.catalogGeneration(), spec.validationAttempt(),
            spec.resourceContextFingerprint(), spec.resourceSnapshots())).toList());
    var source = nodes.get(0).connector();
    var fingerprint = PlanningFingerprint.of(RULE.value(),
        List.of(graphFingerprint, basis, source.profile(), source.descriptorDigest()));
    return new ExecutionPlan(RULE, graphFingerprint, basis, fingerprint, nodes, stages, exchanges, terminals);
  }

  static void verify(ExecutionPlan plan) {
    if (!window(plan.graphFingerprint(), plan.nodes()).equals(plan))
      throw new IllegalArgumentException("WINDOW_PLAN_MISMATCH");
  }
}
