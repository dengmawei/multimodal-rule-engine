package io.gewu.examples.grid;

import io.gewu.platform.sdk.*;
import java.util.Map;

/** 捕获端口声明完整网格业务结果，外部交付通过宿主连接器结算。 */
public final class GridMetricCapture {
  private GridMetricCapture() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.METRIC, null, GridRecords.GROUP, false, false, Map.of()); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) { return GridOperator.HOST_CONNECTOR; }
  }
}
