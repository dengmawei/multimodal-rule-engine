package io.gewu.examples.groupalarm;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;

/** 声明受控输入的 APPEND 测量流。外部接纳及有序进度由绑定的宿主连接器负责。 */
public final class TemperatureSource {
  private TemperatureSource() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(null, Map.of("out", TemperatureContracts.SOURCE), TemperatureContracts.DEVICE, false, Map.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return StatelessOperator.HOST_CONNECTOR;
    }
  }
}
