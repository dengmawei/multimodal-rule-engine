package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;
import java.util.Set;

/** 只有 GOOD 有效样本进入温度链。坏记录按原来源身份走可审计终结端口。 */
public final class QualityGate {
  private static final String ERROR_PORT = "quality-error";

  private QualityGate() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.SOURCE,
          Map.of("out", TemperatureContracts.GOOD_MEASUREMENT, ERROR_PORT, TemperatureContracts.ERROR),
          TemperatureContracts.DEVICE, false, Map.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new StatelessOperator(QualityGate::validate);
    }
  }

  private static void validate(InputEvent input, OutputCollector output) {
    var event = input.event();
    String eventId = event.eventId().value();
    if (!event.quality().flags().equals(Set.of("GOOD"))) {
      output.emit(ERROR_PORT, TemperatureRecords.error(event, eventId, "BAD_QUALITY"));
      return;
    }
    if (!(event.payload().values().get("value") instanceof DecimalValue value) || value.value().signum() < 0) {
      output.emit(ERROR_PORT, TemperatureRecords.error(event, eventId, "INVALID_KELVIN"));
      return;
    }

    output.emit("out", TemperatureRecords.output(TemperatureContracts.GOOD_MEASUREMENT, event.entityKey(), event.eventTime(),
        Map.of("value", value, "sourceEventId", new TextValue(eventId)), event.quality(), new RecordChange.Append()));
  }
}
