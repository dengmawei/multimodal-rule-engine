package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 对子进程实际产出的两个节点直接验证计划公共字段。这里只检查受管规则，不伪造整图准入回执。 */
public final class WindowAdmission {
  private WindowAdmission() {}

  public static void verify(ResolvedNode member, ResolvedNode group, Map<Identity, ResourceSnapshot> relation,
                            RuntimeWindow.Policy policy, String metric) {
    var windows = new HashMap<Identity, ManagedRules.Window>();
    var version = new Revision("1");
    var assets = new Assets(new AssetResourceRef.ReadScope(new Identity("space"), Set.of()), Map.of(), Map.of());
    for (var node : List.of(member, group)) {
      var id = node.nodeId();
      var resources = node == member ? Map.<Identity, ResourceSnapshot>of() : relation;
      var context = new PackagePlanningWire.Context(version, resources);
      var spec = new ExecutionPlan.NodeSpec(node, version, new Identity("attempt"), ExecutionPlan.Role.OPERATOR,
          null, PlanningFingerprint.of("node-resource-context-v1", context), resources);
      var profile = ManagedProfile.require(node, node.requiredCapabilities());
      var missing = new Target(node.requiredCapabilities(), Set.of(), Set.of(), Map.of(), Set.of(), true);
      boolean strict = policy == RuntimeWindow.Policy.STRICT;
      var failure = assertThrows(Rejected.class, () -> new ManagedRules(spec, missing, assets).clock(profile));
      assertEquals(strict ? "TRUSTED_PROGRESS_REQUIRED" : "RELIABLE_CUTOFF_REQUIRED", failure.getMessage());

      var target = new Target(node.requiredCapabilities(), Set.of(), Set.of(),
          strict ? Map.of(id, RuntimeWindow.ProgressSource.VERIFIED_MARKER) : Map.of(),
          strict ? Set.of() : Set.of(id), true);
      var rules = new ManagedRules(spec, target, assets);
      assertFalse(rules.clock(profile).isBlank());
      var window = rules.window();
      assertEquals(0, window.startMillis());
      assertEquals(10000, window.endMillis());
      assertEquals(metric, window.metric());
      assertEquals("℃", window.unit());
      windows.put(id, window);
    }
    ManagedRules.inherit(group.nodeId(), List.of(member.nodeId()), windows);
    assertEquals(windows.get(member.nodeId()), windows.get(group.nodeId()));
  }
}
