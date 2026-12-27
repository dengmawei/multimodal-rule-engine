package io.gewu.platform.control.application;

import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.control.domain.PointCompatibility;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.SamplingTransfer.*;
import java.util.*;
import static io.gewu.platform.control.application.SamplingProtection.*;

/** 只按原分区认领状态。没有转换器时，状态、上游边、来源以及输出依赖均须可原样解释。 */
final class SamplingHandover {
  private SamplingHandover() {}

  /** 发布版本本身随换版变化。只有该字段可变，仍逐项比较策略、映射、算子、状态和资源。 */
  private static boolean equivalent(ExecutionPlan.NodeSpec old, ExecutionPlan.NodeSpec next, String from, String to) {
    if (next == null) return false;
    if (old.role() != ExecutionPlan.Role.SINK) return old.equals(next);
    var a = old.resolved();
    var b = next.resolved();
    var config = new HashMap<>(a.canonicalConfig().value().values());
    var previous = config.replace("ruleVersion", new TextValue(to));
    if (!new TextValue(from).equals(previous)
        || !config.equals(b.canonicalConfig().value().values())) return false;
    var normalized = new ResolvedNode(b.nodeId(), b.operatorType(), b.packageDigest(),
        a.canonicalConfig(), a.configFingerprint(), b.portShape(), b.outputContracts(), b.stateDescriptors(),
        b.requirements(), b.fixedDependencies(), b.requiredCapabilities(), b.diagnostics(), b.asyncOperation(), b.codecs());
    return old.equals(new ExecutionPlan.NodeSpec(normalized, next.catalogGeneration(), next.validationAttempt(),
        next.role(), next.connector(), next.resourceContextFingerprint(), next.resourceSnapshots()));
  }

  static PointCompatibility compare(Material from, Material to) {
    return compare(from, to, ExecutionPlanCodec.read(from.frozen()));
  }

  static PointCompatibility compare(Material from, Material to, ExecutionPlan before) {
    var after = ExecutionPlanCodec.read(to.frozen());
    var affected = new LinkedHashSet<String>();
    var differences = new ArrayList<String>();
    var nodes = new HashMap<String, ExecutionPlan.NodeSpec>();
    after.nodes().forEach(node -> nodes.put(node.resolved().nodeId().value(), node));
    boolean changed = !new HashSet<>(evidence(from).snapshots()).equals(new HashSet<>(evidence(to).snapshots()));
    if (changed) differences.add("输入快照或测点绑定变化");
    var previous = outputs(from, before);
    var nextOutputs = outputs(to, after);
    if (!previous.equals(nextOutputs)) {
      differences.add("实际写点或依赖变化");
      previous.forEach(output -> affected.add(output.node().value()));
      nextOutputs.forEach(output -> affected.add(output.node().value()));
    }

    for (var old : before.nodes()) {
      var id = old.resolved().nodeId().value();
      var next = nodes.remove(id);
      if (!equivalent(old, next, from.version(), to.version()) || changed && old.role() == ExecutionPlan.Role.SOURCE) {
        affected.add(id);
        differences.add(id + " 的算子、状态格式、配置或资源绑定变化");
      }
    }
    if (!nodes.isEmpty()) differences.add("新增节点缺少可继承的分区");
    affected.addAll(nodes.keySet());
    if (!before.stages().equals(after.stages()) || !before.exchanges().equals(after.exchanges())
        || !before.terminals().equals(after.terminals())) {
      differences.add("阶段、分区路由或上游端口变化");
      before.nodes().forEach(n -> affected.add(n.resolved().nodeId().value()));
    }
    if (affected.isEmpty()) differences.add("冻结输入、计算状态与原目标绑定一致");
    return new PointCompatibility(from.version(), to.version(), List.copyOf(affected), List.copyOf(differences));
  }

  static List<Segment> seal(State state, Report report, Action action) {
    if (action == Action.ROLLBACK && report.cuts().stream().flatMap(c -> c.deliveries().stream())
        .anyMatch(d -> d.progress().state() != ResultDelivery.State.ACKNOWLEDGED
            && d.progress().state() != ResultDelivery.State.PENDING))
      throw new RunStartException("PREVIOUS_TARGET_UNSETTLED", 409);

    return report.cuts().stream().map(cut -> new Segment(state.operation(), state.baseEpoch(),
        state.epoch(), cut.start(), cut.head())).toList();
  }

  static Map<String,String> position(PartitionCommit.Boundary head) {
    return Map.of("stageId", head.partition().stageId().value(), "partitionId", head.partition().partitionId().value(),
        "nextPosition", Long.toString(head.nextPosition()), "frameDigest", head.frameDigest().value());
  }

  private static List<Map<String,String>> responsibilities(Cut cut, long after, long through) {
    return cut.deliveries().stream().filter(d -> d.epoch() > after && d.epoch() <= through)
        .map(d -> PointRunView.deliveryIdentity(new PartitionDelivery.Status(d.progress(), null,
            PartitionDelivery.Hold.NONE))).toList();
  }

  static Map<String,Object> project(State state, Report report) {
    var parts = new ArrayList<Map<String,Object>>();
    var segments = new ArrayList<Map<String,Object>>();
    var deliveries = new ArrayList<Map<String,String>>();
    var byPartition = new HashMap<List<String>, Cut>();
    for (var cut : report.cuts()) {
      var item = new LinkedHashMap<String,Object>(position(cut.head()));
      var key = cut.owner().partition();
      byPartition.put(List.of(key.stageId().value(), key.partitionId().value()), cut);
      item.put("startPosition", Long.toString(cut.start().nextPosition()));
      item.put("commitSeq", Long.toString(cut.head().commitSeq() - cut.start().commitSeq()));
      if (cut.lastPosition() != null) {
        // 定时帧也占提交序号，但不消耗输入。不得把下一条输入标成已经计算。
        if (cut.lastPosition() == cut.head().nextPosition()) item.put("timer", true);
        else item.put("lastPosition", Long.toString(cut.lastPosition()));
        item.put("stateOnly", cut.stateOnly());
      }
      parts.add(item);
      deliveries.addAll(responsibilities(cut, state.baseEpoch(), state.epoch()));
    }
    for (var segment : state.history()) {
      var key = segment.end().partition();
      var cut = byPartition.get(List.of(key.stageId().value(), key.partitionId().value()));
      var item = new LinkedHashMap<String,Object>(position(segment.end()));
      item.put("version", key.version().value());
      item.put("epoch", Long.toString(segment.epoch()));
      item.put("commitSeq", Long.toString(segment.end().commitSeq() - segment.start().commitSeq()));
      item.put("deliveries", responsibilities(cut, segment.baseEpoch(), segment.epoch()));
      segments.add(item);
    }
    var result = new LinkedHashMap<String,Object>();
    if (parts.size() == 1) result.putAll(parts.get(0));
    result.put("partitions", parts);
    result.put("segments", segments);
    result.put("deliveries", deliveries);
    result.put("partitionReceipt", true);
    return result;
  }
}
