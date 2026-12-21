package io.gewu.platform.control.domain;

import io.gewu.platform.control.domain.PointRule.Material;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.util.*;

/** 当前执行器只有最近值这一种状态，没有格式迁移器。仅允许输出版本和目标清单变化。 */
public record PointCompatibility(String from, String to, List<String> affected, List<String> differences) {
  public boolean compatible() { return affected.isEmpty(); }

  public static PointCompatibility compare(Material current, Material candidate, String space) {
    var before = ExecutionPlanCodec.read(current.frozen());
    var after = ExecutionPlanCodec.read(candidate.frozen());
    var affected = new LinkedHashSet<String>();
    var differences = new ArrayList<String>();
    var nodes = new HashMap<String, ExecutionPlan.NodeSpec>();
    after.nodes().forEach(node -> nodes.put(node.resolved().operatorType(), node));
    var previous = current.snapshot(space);
    var next = candidate.snapshot(space);
    boolean changed = !previous.equals(next);
    if (changed) {
      differences.add("输入快照 R" + previous.ref().revision().value() + " → R" + next.ref().revision().value());
      for (var id : previous.members()) {
        if (!Objects.equals(previous.bindings().get(id), next.bindings().get(id))) {
          differences.add(id.value() + " 的测点绑定已变化");
        }
      }
    }
    for (var old : before.nodes()) {
      var spec = old.resolved();
      var id = spec.nodeId().value();
      var replacement = nodes.get(spec.operatorType());
      if (replacement == null || !spec.nodeId().equals(replacement.resolved().nodeId())) {
        affected.add(id);
        differences.add(id + " 节点身份变化");
        continue;
      }
      var fresh = replacement.resolved();
      if (!spec.stateDescriptors().equals(fresh.stateDescriptors())) {
        affected.add(id);
        differences.add(id + " 状态格式变化");
      }
      if (spec.operatorType().equals("gewu.result.output")) {
        if (!spec.packageDigest().equals(fresh.packageDigest()) || !Objects.equals(old.connector(), replacement.connector())
            || !old.catalogGeneration().equals(replacement.catalogGeneration())
            || !old.validationAttempt().equals(replacement.validationAttempt())
            || !spec.portShape().equals(fresh.portShape()) || !spec.requirements().equals(fresh.requirements())) {
          affected.add(id);
          differences.add(id + " 输出依赖变化");
        }
      } else if (!old.equals(replacement)) {
        affected.add(id);
        differences.add(id + " 上游依赖或配置变化");
      }
      if (changed && !spec.stateDescriptors().isEmpty()) affected.add(id);
    }
    return new PointCompatibility(current.version(), candidate.version(), List.copyOf(affected), List.copyOf(differences));
  }
}
