package io.gewu.examples.grid;

import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.*;
import java.util.HashMap;
import java.util.Map;

/** 固定关系产生机组键，物理重分区仍由 Exchange 完成。 */
public final class GridRelation {
  private GridRelation() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.FILLED, GridRecords.RELATED, GridRecords.DEVICE, true, false, Map.of()); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var relation = GridOperator.membership(node, context);
      var grid = GridDefinition.read(node.canonicalConfig());
      return GridOperator.stateless((input, output) -> {
        var event = input.event();
        GridRecords.checkSlot(grid, event.payload(), event.eventTime());
        String device = GridRecords.key(event.entityKey());
        if (!context.current().businessKey().equals(event.entityKey()) || !device.equals(GridRecords.text(event.payload(), "deviceId"))) {
          throw new IllegalArgumentException("GRID_RELATION_DEVICE_KEY_MISMATCH");
        }
        String group = relation.group(device);

        var fields = new HashMap<>(event.payload().values());
        fields.put("groupId", new TextValue(group));
        output.emit("out", GridRecords.output(GridRecords.RELATED, group, event.eventTime(), fields,
            GridRecords.text(event.payload(), "slotQuality"), event.quality().origins()));
      });
    }
  }
}
