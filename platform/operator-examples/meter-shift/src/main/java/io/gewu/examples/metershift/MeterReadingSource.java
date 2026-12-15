package io.gewu.examples.metershift;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;
import java.util.Set;

/** 设备标识用于受控有限来源绑定。输入可靠接管及 END 转递由正式连接器负责。 */
public final class MeterReadingSource {
  private MeterReadingSource() {}

  public static final class Planner extends MeterPlanner {
    public Planner() {
      super(null, Map.of("out", MeterContracts.SOURCE), Set.of("meterId"), Set.of());
    }

    @Override void validate(MeterConfiguration settings) {
      settings.identity("meterId");
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return MeterOperator.CONNECTOR;
    }
  }
}
