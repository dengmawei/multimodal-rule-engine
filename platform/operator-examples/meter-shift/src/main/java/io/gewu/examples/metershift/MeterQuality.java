package io.gewu.examples.metershift;

import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 坏值一份进入显式审计，一份作为未知标记进入表计时间线。禁止用坏值替换有效读数。 */
public final class MeterQuality {
  private MeterQuality() {}

  public static final class Planner extends MeterPlanner {
    public Planner() {
      super(MeterContracts.SOURCE, Map.of("out", MeterContracts.CHECKED, "error", MeterContracts.ERROR), Set.of(), Set.of());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new MeterOperator() {
        @Override public void onEvent(InputEvent input, OutputCollector output) {
          var event = input.event();
          var fields = new HashMap<>(event.payload().values());
          var value = MeterRecords.amount(event.payload(), "value");
          var wrap = fields.get("rollovers");
          var generation = MeterRecords.string(event.payload(), "generation");
          String invalid = value == null || value.signum() < 0
              || wrap instanceof Int32Value count && count.value() < 0 || generation.isBlank()
              || !event.quality().flags().equals(Set.of("GOOD")) ? "INVALID_READING" : null;

          fields.put("sourceEventId", MeterRecords.text(event.eventId().value()));
          fields.put("invalidReason", invalid == null ? NullValue.INSTANCE : MeterRecords.text(invalid));
          output.emit("out", MeterRecords.output(MeterContracts.CHECKED_KIND, event.entityKey(), event.eventTime(),
              MeterRecords.object(fields), invalid == null ? "GOOD" : "BAD"));
          if (invalid != null) output.emit("error", MeterRecords.error(event, invalid));
        }
      };
    }
  }
}
