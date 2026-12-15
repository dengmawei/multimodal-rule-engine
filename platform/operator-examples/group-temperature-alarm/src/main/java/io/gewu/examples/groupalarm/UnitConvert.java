package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.math.BigDecimal;
import java.util.Map;

/** 在固定端口之间精确换算 K 到 Cel。事件时间和原始采样身份随记录传递。 */
public final class UnitConvert {
  private static final BigDecimal ZERO_CELSIUS_KELVIN = new BigDecimal("273.15");

  private UnitConvert() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.GOOD_MEASUREMENT, Map.of("out", TemperatureContracts.CELSIUS),
          TemperatureContracts.DEVICE, false, Map.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new StatelessOperator(UnitConvert::convert);
    }
  }

  private static void convert(InputEvent input, OutputCollector output) {
    var event = input.event();
    var kelvin = (DecimalValue) event.payload().values().get("value");
    var celsius = new DecimalValue(kelvin.value().subtract(ZERO_CELSIUS_KELVIN));
    output.emit("out", TemperatureRecords.output(TemperatureContracts.CELSIUS, event.entityKey(), event.eventTime(),
        Map.of("temperature", celsius, "sourceEventId", event.payload().values().get("sourceEventId")),
        event.quality(), new RecordChange.Append()));
  }
}
