package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.members.MemberPlan.*;

/**
 * 供编译端在隔离解析后选择整对实现，不装入任一插件。候选必须来自已校验的包和授权快照。
 * 仅放行本轮逐笔核过的二进制版本，重新构建后摘要改变须重验。运行端没有切换入口。
 */
public record MemberImplementation(ResolvedNode relation, ResolvedNode statistics) {
  private static final PackageDigest FULL_GROUP =
      new PackageDigest("sha256:c624956941ff33e3e75ccea1af0ab8a925acad10da9f75c094c967c232811764");
  private static final PackageDigest FULL_STATS =
      new PackageDigest("sha256:2ad6a16954d77e1fd264ea1cd642dbe596714830c29d1752caf54374be04e91b");
  private static final PackageDigest DELTA_GROUP =
      new PackageDigest("sha256:932b04852965a4f808c567fec7ad53e8d79c12b6d927bca97617f28422a16b44");
  private static final PackageDigest DELTA_STATS =
      new PackageDigest("sha256:a748cb268ad291d136647d89c1befc7960726954a69362d0465d1db129934dd2");

  /** consumers 为原 members 端口全部出边的目标节点，重复边也须保留。预算按组键合计。 */
  public MemberImplementation select(List<Identity> consumers, Optional<MemberImplementation> candidate,
      long stateBudgetBytes) {
    check(matches(FULL_GROUP, FULL_STATS), "FULL_PAIR_REQUIRED");
    var selected = candidate.filter(pair -> consumers.equals(List.of(statistics.nodeId()))
        && pair.matches(DELTA_GROUP, DELTA_STATS)
        && equivalentBinding(relation, pair.relation)
        && equivalentBinding(statistics, pair.statistics)
        && statistics.outputContracts().equals(pair.statistics.outputContracts())).orElse(this);

    long bytes = 0;
    for (var node : List.of(selected.relation, selected.statistics))
      for (var state : node.stateDescriptors()) bytes = Math.addExact(bytes, state.resourceLimit().maximumBytes());
    check(bytes <= stateBudgetBytes, "MEMBER_STATE_BUDGET");
    return selected;
  }

  private boolean matches(PackageDigest group, PackageDigest stats) {
    return relation.packageDigest().equals(group) && statistics.packageDigest().equals(stats)
        && relation.diagnostics().isEmpty() && statistics.diagnostics().isEmpty()
        && relation.operatorType().equals("relation.group") && statistics.operatorType().equals("collection.statistics")
        && relation.fixedDependencies().equals(statistics.fixedDependencies())
        && relation.nodeId().value().equals(text(statistics.canonicalConfig().value(), "node"));
  }

  private static boolean equivalentBinding(ResolvedNode original, ResolvedNode candidate) {
    return original.nodeId().equals(candidate.nodeId())
        && original.configFingerprint().equals(candidate.configFingerprint())
        && original.fixedDependencies().equals(candidate.fixedDependencies())
        && original.requirements().equals(candidate.requirements());
  }
}
