package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 用编译器自身的时钟准入规则检查精确节点，独立验证缺可靠截止的目标。未模拟安装回执。 */
public final class ReportClockCheck {
  public static void check(ResolvedNode node, Map<Identity, ResourceSnapshot> snapshots) {
    var version = new Revision("1");
    var context = new PackagePlanningWire.Context(version, snapshots);
    var spec = new ExecutionPlan.NodeSpec(node, version, new Identity("local-probe"), ExecutionPlan.Role.OPERATOR,
        null, PlanningFingerprint.of("node-resource-context-v1", context), snapshots);
    var profile = ManagedProfile.require(node, node.requiredCapabilities());
    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, new Identity("public-value-json"), version),
        new Format(StateDescriptor.Kind.MAP, new Identity("public-value-json"), version));
    var assets = new Assets(new AssetResourceRef.ReadScope(new Identity("plant"), Set.of()), Map.of(), Map.of());
    var allowed = new Target(node.requiredCapabilities(), formats, Set.of(node.requirements().resourceClass()),
        Map.of(), Set.of(node.nodeId()), true);
    assertTrue(new ManagedRules(spec, allowed, assets).clock(profile).contains("按已收"));
    var rejected = new Target(allowed.capabilities(), formats, allowed.resourceClasses(), Map.of(), Set.of(), true);
    var error = assertThrows(Rejected.class, () -> new ManagedRules(spec, rejected, assets).clock(profile));
    assertEquals("RELIABLE_CUTOFF_REQUIRED", error.getMessage());
    System.out.println("ManagedRules TIMELY OK / " + error.getMessage() + " " + error.pointer());
  }
}
