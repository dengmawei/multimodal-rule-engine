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

/** 实际输入来自授权的隔离样本，末端只收集结果，不实例化正式连接器。 */
public record TrialPlan(PlanView compiled, PlanRef ref, boolean window, boolean strict,
                        Identity group, Set<Identity> sources, List<NodeSpec> chain,
                        BindingSnapshot binding, long validMillis) {
  static final String STATS = "gewu.industrial.window-statistics";
  static final String GROUP = "gewu.industrial.same-window";
  static final String CONDITION = "condition.evaluate";
  static final String ALARM = "alarm.sustained";
  static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE");

  public TrialPlan {
    // 旁路必须来自专用隔离准入。回放链只可读取同一原图的五个节点。
    if (compiled.graph().alarmDelivery() != null) {
      require(compiled instanceof AlarmAdmission.IsolatedAlarm && compiled.graph().nodes().equals(chain)
          && binding instanceof AssetBindingSnapshot && strict && !window, "TRIAL_CHAIN_REQUIRED");
    }
  }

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
        Set.copyOf(sources), List.copyOf(chain), null, 0);
  }

  boolean meter() { return MeterPlan.uses(compiled.graph()); }
  boolean power() { return PowerPlan.uses(compiled.graph()); }
  AssetBindingSnapshot sampleSnapshot() {
    if (binding instanceof AssetBindingSnapshot single) return single;
    throw new GraphException("SCENARIO_TRIAL_BINDING_CHANGED", 409);
  }

  Plan preview() {
    var detail = compiled.preview(ref.graph(), "trial", 0, chain.get(chain.size() - 1).resolved().nodeId(),
        ref.resourceSnapshotId());
    String prefix = power() ? "功率分钟积分按设备可信进度结算，原样本有效期 " + validMillis + " 毫秒。只收集结果，不外发。"
        : meter() ? "表底差值分别进入班次与自然日，按各自日历和截止结算。"
        : binding == null ? "" : "机组告警至计数，逐泵有效期 " + validMillis + " 毫秒。"
            + (compiled.graph().alarmDelivery() == null ? "" : "保留告警目标，仅收集隔离结果，不外发。");
    return new Plan(detail.previewId(), detail.editSequence(), ref, detail.scope(), detail.requiredCapabilities(),
        prefix + detail.explanation());
  }

  /** 以冻结内容比较，图修订和布局本身不改变计算。未知的计划语义变化按公式变更处理。 */
  public record Impact(String inputs, String time, String formula, String alarm, String target, String layout,
                       String description) {}

  public Impact impact(String layout, String description, String target) {
    var source = chain.get(0);
    var first = chain.get(1);
    var last = chain.get(chain.size() - 1);
    var definition = last.resolved().canonicalConfig().value().values();
    var inputs = PlanningFingerprint.of("trial-inputs", List.of(source.resolved(), sources, ref.resourceSnapshotId(),
        last.resourceSnapshots(), group)).value();
    var time = PlanningFingerprint.of("trial-time", List.of(strict,
        definition.getOrDefault("window", NullValue.INSTANCE))).value();
    var formula = PlanningFingerprint.of("trial-formula", List.of(first.resolved(),
        window ? last.resolved() : last.resolved().nodeId(), compiled.fingerprint())).value();
    if (power()) {
      // 功率试算只对本次保存的原图修订和目录有效，不能拿旧报告复核另一个终点。
      time = PlanningFingerprint.of("trial-power-time", List.of(definition, validMillis)).value();
      formula = PlanningFingerprint.of("trial-power-formula", List.of(formula, ref.planFingerprint())).value();
      return new Impact(inputs, time, formula, "", target, layout, description);
    }
    if (meter()) {
      time = PlanningFingerprint.of("trial-meter-time", List.of(chain.get(2).resolved().canonicalConfig().value(),
          last.resolved().canonicalConfig().value(), last.resourceSnapshots())).value();
    } else if (binding != null) {
      time = PlanningFingerprint.of("trial-alarm-time", List.of(time, validMillis)).value();
      // 旁路试算严格绑定当前修订和授权脚本，不能凭一次旧审阅跨修订复用。
      if (compiled.graph().alarmDelivery() != null)
        formula = PlanningFingerprint.of("trial-alarm-delivery-formula-v1", List.of(formula, ref.planFingerprint())).value();
    }
    return new Impact(inputs, time, formula, window || meter() ? "" : PlanningFingerprint.of("trial-alarm", chain.get(2).resolved()).value(),
        target, layout, description);
  }
}
