package io.gewu.platform.control.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.Policy;
import io.gewu.platform.contracts.RuntimeWindow.ProgressSource;
import io.gewu.platform.contracts.SourceCatalog.PointKey;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.*;
import java.util.*;

/** 只接收宿主已授权的解析声明、业务绑定和来源能力。发布者不能通过减少分区或自报水位获得完整性承诺。 */
public final class IngressPlanner {
  private IngressPlanner() {}

  public static IngressBranch freeze(
      DataStreamContract parser, Set<Integer> partitions, Map<Identity, Set<Integer>> provenRoutes,
      ProgressSource capability, long disorderMillis, Identity branch, Identity subject,
      Policy policy, long validForMillis, Collection<PointKey> bindings) {
    var source = SourceCatalog.Source.of(parser.ref());
    var points = new HashMap<Lane, List<Identity>>();
    for (var point : bindings) {
      if (!source.equals(point.device().source())) throw new IllegalArgumentException("INGRESS_WRONG_SOURCE");

      // 没有隔离证明时保留所有可能分区。合并同设备多个角色，单条上报只触发一次。
      var device = point.device().deviceId();
      var routes = provenRoutes.getOrDefault(device, partitions);
      if (routes.isEmpty()) throw new IllegalArgumentException("INGRESS_ROUTE_MISSING");
      for (var partition : routes)
        points.computeIfAbsent(new Lane(partition, device), ignored -> new ArrayList<>()).add(point.pointCode());
    }

    var plan = new IngressBranch(parser.ref(), branch, subject, policy,
        policy == Policy.STRICT ? capability : ProgressSource.NONE,
        policy == Policy.STRICT ? disorderMillis : 0, validForMillis,
        points.entrySet().stream().map(e -> new Input(e.getKey(), e.getValue())).toList());
    plan.requireSource(parser, partitions);
    return plan;
  }
}
