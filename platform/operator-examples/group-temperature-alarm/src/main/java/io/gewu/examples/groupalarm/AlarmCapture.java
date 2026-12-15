package io.gewu.examples.groupalarm;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;

/** 声明告警 APPEND 终点。捕获、外部交付以及它们各自的进度由宿主连接器负责。 */
public final class AlarmCapture {
  private AlarmCapture() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.ALARM, Map.of(), TemperatureContracts.GROUP, false, Map.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return StatelessOperator.HOST_CONNECTOR;
    }
  }
}
