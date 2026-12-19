package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.InputContracts;
import java.util.List;

/** 图分析与隔离进程复核使用同一套已准入的严格事件兼容规则。 */
public final class PlanningContractChecks {
  private PlanningContractChecks() {}

  public record Mismatch(String code, String fieldPath) {}

  /** null 表示在当前公共契约可表达的范围内兼容。 */
  public static Mismatch compare(PortContract.EventRequirement wanted, EventContract provided) {
    var change = provided.changeSemantics();
    var field = compareFields(wanted, provided);
    // 事件种类等整体约束仍优先报原错误码，同时指出首个不兼容字段，便于在图上修正误接。
    if (!wanted.acceptedKinds().containsAll(provided.recordKinds())
        || !wanted.acceptedChanges().containsAll(change.modes())
        || wanted.timeDomain() != provided.timeSemantics().domain()
        || !wanted.acceptedQuality().containsAll(provided.qualityCodes())
        || wanted.completeChangesRequired() && !change.completeChanges()
        || change.deletesAllowed() && !wanted.acceptsDeletes())
      return new Mismatch("EVENT_INCOMPATIBLE", field == null ? null : field.fieldPath());
    return field;
  }

  private static Mismatch compareFields(PortContract.EventRequirement wanted, EventContract provided) {
    for (var requirement : wanted.fields()) {
      var field = provided.fields().get(requirement.path());
      if (field == null || !field.required()) return new Mismatch("FIELD_MISSING", requirement.path());
      ValueType type = field.type();
      if (type instanceof ValueType.NullableType nullable) {
        if (!requirement.nullable()) return new Mismatch("FIELD_NULLABLE", requirement.path());
        type = nullable.type();
      }
      if (!type.equals(requirement.type())) return new Mismatch("FIELD_TYPE_MISMATCH", requirement.path());
      // 转换必须由图中显式节点完成。来源未声明单位时也无法满足明确的单位要求。
      if (requirement.unit() != null && !requirement.unit().equals(field.unit()))
        return new Mismatch("FIELD_UNIT_MISMATCH", requirement.path());
    }
    return null;
  }

  public static boolean matchesInherited(PortContract port, EventContract output, InputContracts inputs) {
    if (port.outputRule() != PortContract.OutputRule.INHERIT) return true;
    var edges = inputs.byPort().getOrDefault(port.inheritedInputPort(), List.of());
    return !edges.isEmpty() && edges.stream().allMatch(edge -> edge.contract().equals(output));
  }
}
