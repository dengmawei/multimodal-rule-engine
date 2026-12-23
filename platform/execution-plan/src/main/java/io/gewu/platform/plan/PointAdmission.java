package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;

/** 测点计划的单快照只读准入。调用方先验证冻结计划、包及用户授权，不接受浏览器提供的宿主证据。 */
public final class PointAdmission {
  private PointAdmission() {}

  public enum Phase { PUBLISH, START }

  public record Host(WorkerPreparation.IdentityProof identity, Set<String> capabilities, int availableSlots) {
    public Host {
      Objects.requireNonNull(identity);
      capabilities = Set.copyOf(capabilities);
      if (availableSlots < 0) throw new IllegalArgumentException("INVALID_CAPACITY");
    }
  }

  public record Decision(String code, List<String> nodeIds, List<String> added, List<String> removed,
      List<String> missing, List<String> bindingChanges, boolean trafficWarning) {
    static Decision result(String code, List<String> nodes) {
      // 当前没有可信流量估计。仅对已通过硬性条件的计划提示，不参与放行。
      return new Decision(code, nodes, List.of(), List.of(), List.of(), List.of(),
          "STARTABLE".equals(code) || "PUBLISHABLE".equals(code));
    }
  }

  public record Scope(SnapshotRef reference, List<String> members, ExecutionPlan plan) {
    private List<String> nodes() {
      return plan.nodes().stream().map(n -> n.resolved().nodeId().value()).toList();
    }

    /** 只报告差异。采纳新范围必须重新选点、编译并确认新的计划指纹。 */
    public Decision compare(List<String> current, List<String> missing, List<String> changed) {
      var added = current.stream().filter(id -> !members.contains(id)).toList();
      var removed = members.stream().filter(id -> !current.contains(id)).toList();
      String reason;
      if (!added.isEmpty() || !removed.isEmpty()) reason = "MEMBERS_CHANGED";
      else if (!missing.isEmpty()) reason = "BINDING_MISSING";
      else if (!changed.isEmpty()) reason = "SNAPSHOT_MISMATCH";
      else return null;

      return new Decision(reason, nodes(), added, removed, missing, changed, false);
    }

    public Decision check(Phase phase, Host host, String grant) {
      var identity = host.identity();
      var prefix = reference.spaceId().value() + "/" + identity.workerId() + "/";
      if (!grant.startsWith(prefix)) return Decision.result("SCOPE_DENIED", List.of());
      if (!grant.equals(prefix + identity.sdkDigest())) return Decision.result("SDK_MISMATCH", nodes());

      var unsupported = plan.nodes().stream().map(ExecutionPlan.NodeSpec::resolved)
          .filter(node -> !host.capabilities().containsAll(node.requiredCapabilities()))
          .map(node -> node.nodeId().value()).toList();
      if (!unsupported.isEmpty()) return Decision.result("CAPABILITY_MISSING", unsupported);

      if (phase == Phase.START && host.availableSlots() == 0) {
        return Decision.result("WAITING_CAPACITY", List.of());
      }
      return Decision.result(phase == Phase.START ? "STARTABLE" : "PUBLISHABLE", List.of());
    }
  }

  public static boolean uses(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(n -> "gewu.member.association".equals(n.resolved().operatorType()));
  }

  public static Scope scope(ExecutionPlan plan, String space) {
    SnapshotRef reference = null;
    List<String> members = null;
    boolean hasSource = false;
    var ids = new HashSet<Identity>();
    for (var spec : plan.nodes()) {
      var node = spec.resolved();
      if (!ids.add(node.nodeId())) throw new IllegalArgumentException("PLAN_MISMATCH");
      boolean source = "gewu.point.input".equals(node.operatorType());
      if (!source && !"gewu.member.association".equals(node.operatorType())) continue;
      hasSource |= source;

      // 每个读点、关联实例都必须证明同一空间、修订和摘要。下游分支数量不影响资产范围。
      var config = node.canonicalConfig().value();
      if (!(config.values().get("snapshot") instanceof ObjectValue snapshot))
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      var ref = new SnapshotRef(new Identity(text(snapshot, "spaceId")), new Identity(text(snapshot, "groupId")),
          new Revision(text(snapshot, "revision")), new PackageDigest(text(snapshot, "contentDigest")));
      if (!space.equals(ref.spaceId().value()) || reference != null && !reference.equals(ref)
          || !Map.of(ref.groupId(), ref.contentDigest()).equals(node.fixedDependencies()))
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      reference = ref;
      if (source) continue;

      if (!ref.groupId().value().equals(text(config, "groupId"))
          || !(config.values().get("members") instanceof ListValue values))
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      var selected = values.values().stream().map(value -> {
        if (value instanceof TextValue member) return member.value();
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      }).toList();
      if (selected.isEmpty() || new HashSet<>(selected).size() != selected.size()
          || members != null && !members.equals(selected))
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      members = selected;
    }
    if (!hasSource || members == null) throw new IllegalArgumentException("PLAN_MISMATCH");
    return new Scope(reference, members, plan);
  }

  /** 旧均温试算、模板和运行观察只实现单条链，进入专用适配前显式拒绝歧义，禁止覆盖同类型分支。 */
  public static void requireTemperatureChain(ExecutionPlan plan) {
    var expected = new HashSet<>(Set.of("gewu.point.input", "gewu.member.association",
        "gewu.set.mean", "gewu.result.output"));
    for (var spec : plan.nodes()) {
      if (!expected.remove(spec.resolved().operatorType())) throw new IllegalArgumentException("PLAN_MISMATCH");
    }
    if (!expected.isEmpty()) throw new IllegalArgumentException("PLAN_MISMATCH");
  }

  private static String text(ObjectValue object, String key) {
    if (object.values().get(key) instanceof TextValue value) return value.value();
    throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
  }
}
