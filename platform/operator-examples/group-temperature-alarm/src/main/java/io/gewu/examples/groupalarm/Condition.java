package io.gewu.examples.groupalarm;

import io.gewu.examples.groupalarm.TemperatureRecords.Outcome;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.BooleanValue;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/** 独立计算三值条件。每个完整修订原样向下游推进，包括值相同但时刻不同的修订。 */
public final class Condition {
  private Condition() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.ASSOCIATION, Map.of("out", TemperatureContracts.CONDITION), TemperatureContracts.GROUP,
          false, Map.of(TemperatureConfig.THRESHOLD, TemperatureConfig::threshold));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      BigDecimal threshold = TemperatureConfig.threshold(node.canonicalConfig());
      return new StatelessOperator((input, output) -> classify(input, output, threshold));
    }
  }

  private static void classify(InputEvent input, OutputCollector output, BigDecimal threshold) {
    var event = input.event();
    var fields = new HashMap<String, PublicValue>(event.payload().values());
    var complete = (BooleanValue) fields.get("membersComplete");
    Outcome outcome = Outcome.UNKNOWN;
    if (complete.value()) {
      var mean = (DecimalValue) fields.get("meanTemperature");
      outcome = mean.value().compareTo(threshold) > 0 ? Outcome.TRUE : Outcome.FALSE;
    }

    fields.put("condition", new TextValue(outcome.name()));
    output.emit("out", TemperatureRecords.output(TemperatureContracts.CONDITION, event.entityKey(), event.eventTime(),
        fields, event.quality(), event.change()));
  }
}
