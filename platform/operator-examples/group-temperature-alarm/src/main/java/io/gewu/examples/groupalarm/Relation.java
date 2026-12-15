package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Map;

/** 依计划固定关系切换机组键。明确保留原设备身份供同刻裁决和成员质量判断使用。 */
public final class Relation {
  private static final String ERROR_PORT = "relation-error";

  private Relation() {}

  public static final class Planner extends TemperaturePlanner {
    public Planner() {
      super(TemperatureContracts.CELSIUS, Map.of("out", TemperatureContracts.RELATED, ERROR_PORT, TemperatureContracts.ERROR),
          TemperatureContracts.DEVICE, true, Map.of(TemperatureConfig.RELATION_ID, TemperatureConfig::relationId));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var relation = FixedRelation.bound(node.canonicalConfig(), context.resources());
      if (!relation.dependencies().equals(node.fixedDependencies())) {
        throw new IllegalArgumentException("TEMPERATURE_RELATION_BINDING_CHANGED");
      }
      return new StatelessOperator((input, output) -> map(input, output, relation));
    }
  }

  private static void map(InputEvent input, OutputCollector output, FixedRelation relation) {
    var event = input.event();
    String deviceId = ((TextValue) event.entityKey()).value();
    String group = relation.groupByDevice().get(deviceId);
    if (group == null) {
      output.emit(ERROR_PORT, TemperatureRecords.error(event,
          TemperatureRecords.text(event.payload(), "sourceEventId"), "DEVICE_NOT_IN_RELATION"));
      return;
    }

    var groupId = new TextValue(group);
    output.emit("out", TemperatureRecords.output(TemperatureContracts.RELATED, groupId, event.eventTime(),
        Map.of("groupId", groupId, "deviceId", event.entityKey(), "temperature", event.payload().values().get("temperature"),
            "sourceEventId", event.payload().values().get("sourceEventId")), event.quality(), new RecordChange.Append()));
  }
}
