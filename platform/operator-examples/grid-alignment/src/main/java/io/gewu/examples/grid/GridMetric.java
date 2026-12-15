package io.gewu.examples.grid;

import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;

/** 在固定成员齐备且合成策略允许时计算均温，保留合成人数及分母。 */
public final class GridMetric {
  private static final String ALLOW_SYNTHETIC = "allowSynthetic";

  private GridMetric() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.GROUP_POINT, GridRecords.METRIC, GridRecords.GROUP, false, false,
        Map.of(ALLOW_SYNTHETIC, GridMetric::allowsSynthetic)); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      boolean allowSynthetic = allowsSynthetic(node.canonicalConfig());
      return GridOperator.stateless((input, output) -> {
        var event = input.event();
        var group = GridRecords.key(event.entityKey());
        if (!group.equals(GridRecords.text(event.payload(), "groupId")) || !event.entityKey().equals(context.current().businessKey())) {
          throw new IllegalArgumentException("GRID_METRIC_GROUP_KEY_MISMATCH");
        }

        var fields = new HashMap<>(event.payload().values());
        var members = ((ListValue) fields.get("members")).values();
        if (members.size() != 2) throw new IllegalArgumentException("GRID_METRIC_MEMBER_COUNT_MISMATCH");
        var sum = BigDecimal.ZERO;
        int synthetic = 0;
        int valid = 0;
        for (var member : members) {
          var sample = (ObjectValue) member;
          if (sample.values().get("value") instanceof DecimalValue value) {
            sum = sum.add(value.value());
            valid++;
          }
          if ("HOLD".equals(GridRecords.text(sample, "slotQuality"))) synthetic++;
        }
        boolean complete = valid == members.size();
        if (complete != ((BooleanValue) fields.get("membersComplete")).value()) {
          throw new IllegalArgumentException("GRID_METRIC_MEMBER_COMPLETENESS_MISMATCH");
        }

        boolean usable = complete && (synthetic == 0 || allowSynthetic);
        fields.put("meanTemperature", usable ? new DecimalValue(sum.divide(BigDecimal.valueOf(members.size()), 6, RoundingMode.HALF_EVEN))
            : NullValue.INSTANCE);
        fields.put("unavailableReason", usable ? NullValue.INSTANCE : new TextValue(complete ? "SYNTHETIC_MEMBER_DISALLOWED" : "MEMBER_MISSING"));
        fields.put("syntheticMembers", new Int32Value(synthetic));
        fields.put("expectedMembers", new Int32Value(members.size()));
        String status = !usable ? "MISSING" : synthetic == 0 ? "ORIGINAL" : "HOLD";
        output.emit("out", GridRecords.output(GridRecords.METRIC, group, event.eventTime(), fields, status, event.quality().origins()));
      });
    }
  }

  private static boolean allowsSynthetic(ConfigView config) {
    var field = config.field(ALLOW_SYNTHETIC);
    if (!field.present()) return true;
    if (field.value() instanceof BooleanValue value) return value.value();
    throw new IllegalArgumentException("GRID_METRIC_SYNTHETIC_POLICY_INVALID");
  }
}
