package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;

/** 仅执行两条已验收的有序链。正式来源替换为样本，末端只收集结果，不实例化连接器。 */
public record TrialPlan(Compiled compiled, PlanRef ref, boolean window, boolean strict,
                        Identity group, Set<Identity> sources, List<NodeSpec> chain) {
  static final String STATS = "gewu.industrial.window-statistics";
  static final String GROUP = "gewu.industrial.same-window";
  static final String CONDITION = "condition.evaluate";
  static final String ALARM = "alarm.sustained";
  static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE");

  static void require(boolean ok, String code) {
    if (!ok) throw new GraphException(code, 409);
  }

  /** 候选选择、分区和资源均来自服务端。可用能力由试算宿主给出，禁止从客户端或节点需求反推。 */
  public static TrialPlan compile(GraphRef graph, ExecutionPlan plan, String snapshotId,
      Map<Identity, Proof> proofs, LogicalPartitionPlan layout, Assets assets) {
    require(plan.nodes().size() == 3 && plan.stages().size() == 3 && plan.exchanges().size() == 2
        && plan.terminals().size() == 1, "TRIAL_CHAIN_REQUIRED");
    var chain = new ArrayList<NodeSpec>();
    var progress = new HashMap<Identity, RuntimeWindow.ProgressSource>();
    var cutoff = new HashSet<Identity>();
    for (var stage : plan.stages()) {
      require(stage.nodeIds().size() == 1, "TRIAL_CHAIN_REQUIRED");
      var id = stage.nodeIds().get(0);
      var node = plan.nodes().stream().filter(n -> n.resolved().nodeId().equals(id)).findFirst().orElseThrow();
      chain.add(node);
      progress.put(id, RuntimeWindow.ProgressSource.VERIFIED_MARKER);
      cutoff.add(id);
    }
    var target = new Target(CAPS, Set.of(new Format(StateDescriptor.Kind.VALUE,
        new Identity("public-value-json"), new Revision("1"))), Set.of(new Identity("default")), progress, cutoff, true);
    var compiled = OperatorPlanAdmission.compile(plan, proofs, target, assets, layout.request(), layout.selected().strategy());
    var first = chain.get(1).resolved();
    var last = chain.get(2).resolved();
    boolean window = STATS.equals(first.operatorType()) && GROUP.equals(last.operatorType());
    require(chain.get(0).role() == Role.SOURCE && chain.get(1).role() == Role.OPERATOR
        && chain.get(2).role() == Role.OPERATOR && (window || CONDITION.equals(first.operatorType())
        && ALARM.equals(last.operatorType())), "TRIAL_CHAIN_REQUIRED");
    for (int i = 0; i < 2; i++) {
      var from = chain.get(i).resolved().nodeId();
      var to = chain.get(i + 1).resolved().nodeId();
      require(plan.exchanges().stream().anyMatch(e -> e.edge().from().equals(new PortRef(from, new Identity("out")))
          && e.edge().to().equals(new PortRef(to, new Identity("in")))
          && e.mode() == (window && to.equals(last.nodeId()) ? Mode.KEY_BY : Mode.FORWARD)), "TRIAL_CHAIN_REQUIRED");
    }
    var sources = new TreeSet<Identity>(Comparator.comparing(Identity::value));
    layout.request().stages().get(0).members().forEach(m -> sources.add(m.key()));
    require(sources.size() <= 16 && (window || sources.size() == 1), "TRIAL_KEY_LIMIT");
    var group = sources.first();
    if (window) {
      var exchange = layout.request().exchanges().stream()
          .filter(e -> e.toStage().equals(plan.stages().get(2).stageId())).findFirst().orElseThrow();
      var snapshot = assets.relations().get(exchange.relationDigest());
      group = snapshot.ref().groupId();
      var members = new TreeMap<String, PublicValue>();
      sources.forEach(s -> members.put(s.value(), new Int32Value(1)));
      var relation = new ObjectValue(Map.of("group", new TextValue(group.value()), "members", new ObjectValue(members)));
      require(chain.get(2).resourceSnapshots().size() == 1 && chain.get(2).resourceSnapshots().values().iterator()
          .next().description().equals(relation) && sources.size() == exchange.links().size(), "TRIAL_RELATION_MISMATCH");
    }

    var policy = last.canonicalConfig().value().values().get("policy");
    require(!window || policy.equals(first.canonicalConfig().value().values().get("policy")), "TRIAL_CLOCK_MISMATCH");
    var ref = compiled.preview(graph, "trial", 0, last.nodeId(), snapshotId).plan();
    return new TrialPlan(compiled, ref, window, policy.equals(new TextValue("STRICT")), group,
        Set.copyOf(sources), List.copyOf(chain));
  }

  /** 以冻结内容比较，图修订和布局本身不改变计算。未知的计划语义变化按公式变更处理。 */
  public record Impact(String inputs, String time, String formula, String alarm, String target, String layout,
                       String description) {}

  public Impact impact(String layout, String description, String target) {
    var source = chain.get(0);
    var first = chain.get(1);
    var last = chain.get(2);
    var definition = last.resolved().canonicalConfig().value().values();
    var inputs = PlanningFingerprint.of("trial-inputs", List.of(source.resolved(), sources, ref.resourceSnapshotId(),
        last.resourceSnapshots(), group)).value();
    var time = PlanningFingerprint.of("trial-time", List.of(strict,
        definition.getOrDefault("window", NullValue.INSTANCE))).value();
    var formula = PlanningFingerprint.of("trial-formula", List.of(first.resolved(),
        window ? last.resolved() : last.resolved().nodeId(), compiled.fingerprint())).value();
    return new Impact(inputs, time, formula, window ? "" : PlanningFingerprint.of("trial-alarm", last.resolved()).value(),
        target, layout, description);
  }
}
