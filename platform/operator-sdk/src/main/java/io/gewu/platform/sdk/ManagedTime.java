package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.Domain;

/** 当前回调专用。毫秒与运行契约一致，窗口由宿主按冻结规则解析。 */
public interface ManagedTime {
  RuntimeWindow windowFor(long eventMillis, Identity specification);

  void register(Identity slot, Domain domain, long dueMillis, PublicValue payload);

  void cancel(Identity slot, Domain domain);

  /** 只取稳定边界。进度、截止序号或定稿时刻变化不能另开一份状态。 */
  static PublicValue.ObjectValue namespace(RuntimeWindow window) {
    return new PublicValue.ObjectValue(java.util.Map.of(
        "branch", new PublicValue.TextValue(window.branchId().value()),
        "start", new PublicValue.Int64Value(window.startMillis()),
        "end", new PublicValue.Int64Value(window.endMillis())));
  }

  ValueType.ObjectType WINDOW_NAMESPACE = new ValueType.ObjectType(java.util.Map.of(
      "branch", new ValueType.FieldSpec(ValueType.Primitive.STRING, true),
      "start", new ValueType.FieldSpec(ValueType.Primitive.INT64, true),
      "end", new ValueType.FieldSpec(ValueType.Primitive.INT64, true)));
}
