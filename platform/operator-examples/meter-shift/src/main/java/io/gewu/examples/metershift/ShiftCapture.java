package io.gewu.examples.metershift;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;
import java.util.Set;

/** 声明班次报告捕获端契约。持久捕获及外部确认由宿主适配器负责。 */
public final class ShiftCapture {
  private ShiftCapture() {}

  public static final class Planner extends MeterPlanner {
    public Planner() {
      super(MeterContracts.REPORT, Map.of(), Set.of(), Set.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return MeterOperator.CONNECTOR;
    }
  }
}
