package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.StageSpec;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.FixedStageRelation;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.List;

/** 为有界运行提供已冻结的空数据 Unit，恢复不依赖设备曾上报。 */
final class FixedTimeUnitKeys {
  private FixedTimeUnitKeys() {}

  static List<TextValue> keys(ExecutionPlan plan, StageSpec stage) {
    if (stage.role() != ExecutionPlan.Role.OPERATOR) return List.of();
    var profile = stage.demands().time().profile();
    if (NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1.equals(profile)) {
      var roster = plan.nodes().stream().flatMap(node -> node.resourceSnapshots().values().stream())
          .filter(snapshot -> snapshot.kind() == ResourceSnapshot.Kind.RELATION).findFirst()
          .orElseThrow(() -> conflict("TIME_EXECUTION_GRID_ROSTER_MISSING"));
      return members(roster, stage.demands().partition().keySemantics().kind());
    }
    if (NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1.equals(profile)) {
      var meterSource = plan.nodes().stream().filter(node -> node.role() == ExecutionPlan.Role.SOURCE
          && node.resolved().outputContracts().values().stream().anyMatch(contract -> contract.recordKinds().contains("meterReading")))
          .findFirst().orElse(null);
      if (meterSource != null
          && meterSource.resolved().canonicalConfig().value().values().get("meterId") instanceof TextValue key) {
        return List.of(new TextValue(new Identity(key.value()).value()));
      }
    }
    if (NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1.equals(profile)) {
      // 工况未上报时也从分析起点承担 UNKNOWN 区间责任。
      return List.of(InputProgress.source(plan).fixedDevice());
    }
    return List.of();
  }

  static List<TextValue> members(ResourceSnapshot roster, String keyKind) {
    var members = FixedStageRelation.members(roster);
    var keys = switch (keyKind) {
      case "device" -> members.values().stream().flatMap(java.util.Collection::stream);
      case "group" -> members.keySet().stream();
      default -> throw conflict("TIME_EXECUTION_GRID_KEY_DOMAIN_INVALID");
    };
    return keys.map(Identity::value).sorted().map(TextValue::new).toList();
  }

  static TextValue restore(Row run, String stageId, String unitId) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = MyBatisStageExchange.stage(plan, new Identity(stageId));
    var domain = stage.demands().partition().keyDomain();
    if (domain == null) throw conflict("TIME_EXECUTION_UNIT_KEY_MATERIAL_MISSING");
    // 与首次授权使用同一哈希身份。没有 DATA 帧时只接受 RunSpec 冻结成员能反查的键。
    return keys(plan, stage).stream().filter(key -> unitId.equals(InitialUnitPreparation.Unit.keyedUnitId(
        run.runScope(), stageId, domain.value(), SampleState.key(domain.value(), key))))
        .findFirst().orElseThrow(() -> conflict("TIME_EXECUTION_UNIT_KEY_MATERIAL_MISSING"));
  }

  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
}
