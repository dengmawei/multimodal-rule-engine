package io.gewu.examples.grid;

import io.gewu.platform.sdk.*;
import java.util.Map;

/** 受控 Source 声明设备摄氏温度测量和质量，端口接管由宿主负责。 */
public final class GridMeasurementSource {
  private GridMeasurementSource() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(null, GridRecords.MEASUREMENT, GridRecords.DEVICE, false, false, Map.of()); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) { return GridOperator.HOST_CONNECTOR; }
  }
}
