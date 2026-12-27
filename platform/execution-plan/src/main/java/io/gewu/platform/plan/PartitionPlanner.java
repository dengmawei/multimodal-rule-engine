package io.gewu.platform.plan;

import io.gewu.platform.contracts.AssetBindingSnapshot;
import io.gewu.platform.contracts.BindingSnapshot;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.MultiRoleSnapshot;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.sdk.NodeRequirements;
import java.util.*;

/** 发布前对比固定键集的两种方案。分区预算按编号给出，和运行时的 Worker、线程或写入代次无关。 */
public final class PartitionPlanner {
  private PartitionPlanner() {}

  public enum Preference { LOW_LATENCY, BALANCED, HIGH_THROUGHPUT, RESOURCE_SAVING }
  public enum Strategy { STABLE, LOAD_AWARE }

  /** 只接受已核实的同版采样。计算与扇出用同一时间单位，溢出时禁止以截断的成本排序。 */
  public record Load(long updatesPerSecond, long computeNanos, int fanOut, long nanosPerOutput) {
    public Load {
      require(updatesPerSecond >= 0 && computeNanos > 0 && fanOut >= 0 && nanosPerOutput >= 0,
          "INVALID_PARTITION_LOAD");
    }

    public long nanosPerSecond() {
      return Math.multiplyExact(updatesPerSecond,
          Math.addExact(computeNanos, Math.multiplyExact(fanOut, nanosPerOutput)));
    }
  }

  public record Member(Identity key, long stateBytes, long timers, Load load) {
    public Member {
      Objects.requireNonNull(key);
      require(stateBytes >= 0 && timers >= 0, "INVALID_PARTITION_DEMAND");
    }

    long cost() { return load == null ? 0 : load.nanosPerSecond(); }
  }

  public record Budget(long stateBytes, long timers, List<Identity> capabilities) {
    public Budget {
      require(stateBytes >= 0 && timers >= 0, "INVALID_PARTITION_BUDGET");
      capabilities = sortedCapabilities(capabilities);
    }
  }

  /** budgets 的下标就是逻辑分区号。没有可信样本时仍须给出固定成员及状态和计时器上界。 */
  public record Stage(
      Identity stageId, NodeRequirements.Partition partition, Identity orderingProfile,
      List<Identity> requiredCapabilities, List<Budget> budgets,
      PackageDigest measurementDigest, List<Member> members) {
    public Stage {
      List.of(stageId, orderingProfile);
      require(partition.keyDomain() != null, "PARTITION_KEY_REQUIRED");
      requiredCapabilities = sortedCapabilities(requiredCapabilities);
      budgets = List.copyOf(budgets);
      members = members.stream().sorted(Comparator.comparing(m -> m.key().value())).toList();
      require(!budgets.isEmpty() && !members.isEmpty(), "EMPTY_PARTITION_SCOPE");
      require(members.stream().map(Member::key).distinct().count() == members.size(), "DUPLICATE_PARTITION_KEY");
      require(members.stream().allMatch(m -> (m.load() == null) == (measurementDigest == null)),
          "INCOMPLETE_PARTITION_MEASUREMENT");
    }
  }

  public record Link(Identity source, Identity destination) {
    public Link { List.of(source, destination); }
  }

  /** 一条跨阶段边形成一个可靠交接通道。同键直传无需关系，换键须由上游已核验的冻结关系逐键证明。 */
  public record Exchange(
      Identity exchangeId, Identity fromStage, Identity toStage,
      PackageDigest relationDigest, List<Link> links) {
    public Exchange {
      List.of(exchangeId, fromStage, toStage);
      links = links.stream().sorted(Comparator.comparing(l -> l.source().value())).toList();
    }

    /** 从资产侧已鉴权并核验摘要的机组快照取全体成员，不能从本批到报设备倒推。 */
    public static Exchange toGroup(
        Identity exchangeId, Identity fromStage, Identity toStage, BindingSnapshot snapshot) {
      Collection<Identity> members = snapshot instanceof AssetBindingSnapshot points
          ? points.members() : ((MultiRoleSnapshot) snapshot).content().members().keySet();
      return new Exchange(exchangeId, fromStage, toStage, snapshot.ref().contentDigest(),
          members.stream().map(member -> new Link(member, snapshot.ref().groupId())).toList());
    }

    private void check(Stage source, Stage target) {
      var destinations = new HashSet<Identity>();
      for (var m : target.members()) destinations.add(m.key());

      if (source.partition().equals(target.partition())) {
        require(relationDigest == null && links.isEmpty(), "UNEXPECTED_PARTITION_REMAP");
        require(source.members().stream().allMatch(m -> destinations.contains(m.key())),
            "PARTITION_FORWARD_OUT_OF_SCOPE");
        return;
      }

      require(relationDigest != null && links.size() == source.members().size(), "PARTITION_RELATION_REQUIRED");
      for (int i = 0; i < links.size(); i++) {
        var link = links.get(i);
        require(link.source().equals(source.members().get(i).key()) && destinations.contains(link.destination()),
            "PARTITION_RELATION_CONFLICT");
      }
    }
  }

  /** 阶段遵循编译后的拓扑顺序。偏好与审定的并发参数只记录在发布依据中，不参与结果身份。 */
  public record Request(
      PackageDigest planFingerprint, Preference preference, int computeConcurrency, int commitConcurrency,
      List<Stage> stages, List<Exchange> exchanges) {
    public Request {
      Objects.requireNonNull(planFingerprint);
      preference = Objects.requireNonNullElse(preference, Preference.BALANCED);
      require(computeConcurrency > 0 && commitConcurrency > 0, "INVALID_PARTITION_CONCURRENCY");
      stages = List.copyOf(stages);
      exchanges = exchanges.stream().sorted(Comparator.comparing(e -> e.exchangeId().value())).toList();
      require(!stages.isEmpty(), "EMPTY_PARTITION_PLAN");

      var order = new HashMap<Identity, Integer>();
      for (var stage : stages)
        require(order.put(stage.stageId(), order.size()) == null, "DUPLICATE_PARTITION_STAGE");

      var ids = new HashSet<Identity>();
      var channels = new HashMap<List<Identity>, Exchange>();
      for (var edge : exchanges) {
        var from = order.get(edge.fromStage());
        var to = order.get(edge.toStage());
        require(from != null && to != null && from < to, "INVALID_PARTITION_EDGE");
        // 同一采样的进出口可以分走两个端口。运行交接按阶段寻址，两个端口必须共用一套关系。
        var prior = channels.putIfAbsent(List.of(edge.fromStage(), edge.toStage()), edge);
        require(ids.add(edge.exchangeId()) && (prior == null || prior.links().equals(edge.links())
                && Objects.equals(prior.relationDigest(), edge.relationDigest())),
            "AMBIGUOUS_PARTITION_EXCHANGE");
        edge.check(stages.get(from), stages.get(to));
      }
    }

    /** 从既有采样图生成跨阶段交接。原编译器先核对成员关系来源、访问权限和资源摘要。 */
    public static Request forSampling(
        ExecutionPlan plan, Preference preference, int computeConcurrency, int commitConcurrency, List<Stage> stages) {
      var request = new Request(plan.planFingerprint(), preference, computeConcurrency, commitConcurrency,
          stages, samplingExchanges(plan));
      request.requireStages(plan);
      return request;
    }

    private static List<Exchange> samplingExchanges(ExecutionPlan plan) {
      SamplingPlan.compile(plan);
      var nodes = new HashMap<Identity, ExecutionPlan.NodeSpec>();
      plan.nodes().forEach(node -> nodes.put(node.resolved().nodeId(), node));
      var exchanges = new ArrayList<Exchange>();
      for (var spec : plan.exchanges()) {
        var target = nodes.get(spec.edge().to().nodeId());
        if (!SamplingPlan.groupsMembers(target, spec.edge().contract())) {
          exchanges.add(new Exchange(spec.exchangeId(), spec.fromStage(), spec.toStage(), null, List.of()));
          continue;
        }

        var relation = target.resourceSnapshots().values().iterator().next();
        var fields = relation.description().values();
        var group = new Identity(((PublicValue.TextValue) fields.get("group")).value());
        var members = ((PublicValue.ObjectValue) fields.get("members")).values().keySet();
        exchanges.add(new Exchange(spec.exchangeId(), spec.fromStage(), spec.toStage(), relation.contentDigest(),
            members.stream().map(member -> new Link(new Identity(member), group)).toList()));
      }
      return exchanges;
    }

    private Set<Identity> requireStages(ExecutionPlan plan) {
      var keyed = plan.stages().stream().filter(s -> s.demands().partition().keyDomain() != null).toList();
      require(planFingerprint.equals(plan.planFingerprint()) && keyed.size() == stages.size(),
          "PARTITION_PLAN_MISMATCH");

      var nodes = new HashMap<Identity, ExecutionPlan.NodeSpec>();
      plan.nodes().forEach(node -> nodes.put(node.resolved().nodeId(), node));
      var ids = new HashSet<Identity>();
      for (int i = 0; i < keyed.size(); i++) {
        var actual = keyed.get(i);
        var stage = stages.get(i);
        require(stage.stageId().equals(actual.stageId()) && stage.partition().equals(actual.demands().partition())
            && stage.orderingProfile().equals(actual.demands().orderingProfile()), "PARTITION_STAGE_MISMATCH");
        // 每键至少容纳全部节点的声明上界。多窗口同时持有等额外空间交由编译端按业务范围核算。
        long requiredBytes = 0;
        for (var nodeId : actual.nodeIds()) {
          var node = nodes.get(nodeId).resolved();
          require(node.requiredCapabilities().stream()
                  .map(Identity::new).allMatch(stage.requiredCapabilities()::contains),
              "PARTITION_CAPABILITY_UNDECLARED");
          for (var state : node.stateDescriptors())
            requiredBytes = Math.addExact(requiredBytes, state.resourceLimit().maximumBytes());
        }
        for (var member : stage.members())
          require(member.stateBytes() >= requiredBytes, "PARTITION_STATE_UNDERESTIMATED");
        ids.add(stage.stageId());
      }
      return ids;
    }

    /** 编译及装载时与已验证的逻辑计划核对。无键入口、终端等仍由原计划负责。 */
    public void requireGraph(ExecutionPlan plan) {
      requireTopology(plan);
      if (SamplingPlan.uses(plan))
        require(new HashSet<>(exchanges).equals(new HashSet<>(samplingExchanges(plan))), "PARTITION_RELATION_MISMATCH");
    }

    /** 受管回调使用独立的关系快照核验。旧采样图仍须由 requireGraph 核对原版成员语义。 */
    void requireTopology(ExecutionPlan plan) {
      var ids = requireStages(plan);
      var remaining = new HashMap<Identity, Exchange>();
      exchanges.forEach(edge -> remaining.put(edge.exchangeId(), edge));
      for (var spec : plan.exchanges()) {
        if (!ids.contains(spec.fromStage()) || !ids.contains(spec.toStage())) continue;
        var edge = remaining.remove(spec.exchangeId());
        require(edge != null && edge.fromStage().equals(spec.fromStage()) && edge.toStage().equals(spec.toStage())
            && (edge.links().isEmpty() || spec.mode() == ExecutionPlan.Mode.KEY_BY), "PARTITION_EXCHANGE_MISMATCH");
      }
      require(remaining.isEmpty(), "PARTITION_EXCHANGE_MISMATCH");
    }
  }

  public record Assignment(Identity key, int partition) {}
  public record Usage(long stateBytes, long timers, long nanosPerSecond) {}
  public record Layout(Identity stageId, Strategy strategy, List<Assignment> assignments, List<Usage> usage) {
    public Layout {
      assignments = List.copyOf(assignments);
      usage = List.copyOf(usage);
    }
  }

  public record Conflict(Identity stageId, Identity key, String reason) {}
  public record Candidate(Strategy strategy, List<Layout> layouts, Conflict conflict) {
    public Candidate { layouts = List.copyOf(layouts); }
  }

  /** 无测量的阶段只生成稳定映射。冲突方案只供诊断，不返回可被误用的半份路由。 */
  public static List<Candidate> compare(Request request) {
    var stable = evaluate(request, Strategy.STABLE);
    return measured(request) ? List.of(stable, evaluate(request, Strategy.LOAD_AWARE)) : List.of(stable);
  }

  private static boolean measured(Request request) {
    return request.stages().stream().anyMatch(stage -> stage.measurementDigest() != null);
  }

  static Candidate evaluate(Request request, Strategy strategy) {
    Objects.requireNonNull(strategy);
    require(strategy == Strategy.STABLE || measured(request), "PARTITION_MEASUREMENT_REQUIRED");
    var layouts = new ArrayList<Layout>();
    for (var stage : request.stages()) {
      var selected = stage.measurementDigest() == null ? Strategy.STABLE : strategy;
      var ordered = new ArrayList<>(stage.members());
      if (selected == Strategy.LOAD_AWARE)
        ordered.sort(Comparator.comparingLong(Member::cost).reversed().thenComparing(m -> m.key().value()));

      int count = stage.budgets().size();
      var usage = new ArrayList<>(Collections.nCopies(count, new Usage(0, 0, 0)));
      var assignments = new ArrayList<Assignment>();
      for (var member : ordered) {
        int index = selected == Strategy.STABLE ? stableIndex(stage, member) : leastBusy(stage, member, usage);
        String reason = index < 0 ? "NO_FEASIBLE_PARTITION" : conflict(stage, member, index, usage.get(index));
        if (reason != null)
          return new Candidate(strategy, List.of(), new Conflict(stage.stageId(), member.key(), reason));

        var used = usage.get(index);
        usage.set(index, new Usage(used.stateBytes() + member.stateBytes(), used.timers() + member.timers(),
            Math.addExact(used.nanosPerSecond(), member.cost())));
        assignments.add(new Assignment(member.key(), index));
      }
      assignments.sort(Comparator.comparing(a -> a.key().value()));
      layouts.add(new Layout(stage.stageId(), selected, assignments, usage));
    }
    return new Candidate(strategy, layouts, null);
  }

  private static int stableIndex(Stage stage, Member member) {
    var digest = PlanningFingerprint.of("business-key-partition-v1",
        List.of(stage.partition().keyDomain(), member.key()));
    long prefix = Long.parseUnsignedLong(digest.value(), 7, 23, 16);
    return (int) Long.remainderUnsigned(prefix, stage.budgets().size());
  }

  private static int leastBusy(Stage stage, Member member, List<Usage> usage) {
    int best = -1;
    for (int i = 0; i < usage.size(); i++) {
      if (conflict(stage, member, i, usage.get(i)) != null) continue;
      if (best < 0 || usage.get(i).nanosPerSecond() < usage.get(best).nanosPerSecond()) best = i;
    }
    return best;
  }

  private static String conflict(Stage stage, Member member, int index, Usage usage) {
    var budget = stage.budgets().get(index);
    if (!budget.capabilities().containsAll(stage.requiredCapabilities())) return "PARTITION_CAPABILITY_MISSING";
    if (member.stateBytes() > budget.stateBytes() - usage.stateBytes()) return "PARTITION_STATE_LIMIT";
    if (member.timers() > budget.timers() - usage.timers()) return "PARTITION_TIMER_LIMIT";
    return null;
  }

  private static List<Identity> sortedCapabilities(List<Identity> values) {
    return values.stream().distinct().sorted(Comparator.comparing(Identity::value)).toList();
  }

  private static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }
}
