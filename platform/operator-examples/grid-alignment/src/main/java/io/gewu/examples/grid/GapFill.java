package io.gewu.examples.grid;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.gewu.examples.grid.GridRecords.required;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 仅从最近的原始 GOOD 槽执行 HOLD，合成槽不写回锚点。 */
public final class GapFill {
  private static final String ANCHOR = "last-original-anchor";
  private static final String AGE = "maxAnchorAgeMillis";
  private static final String LAST = "last-filled-grid-time";
  private static final ValueType.ObjectType ANCHOR_TYPE = new ValueType.ObjectType(Map.of(
      "id", required(STRING), "at", required(TIMESTAMP), "value", required(GridRecords.TEMPERATURE)));

  private GapFill() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.SLOT, GridRecords.FILLED, GridRecords.DEVICE, true, false, Map.of(AGE, GapFill::age)); }

    @Override List<StateDescriptor> states(ResolveContext context) {
      return List.of(GridOperator.state(context.nodeId(), ANCHOR, GridRecords.DEVICE, ANCHOR_TYPE, null, 512),
          GridOperator.state(context.nodeId(), LAST, GridRecords.DEVICE, INT64, null, 64));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new Filler(node, context, GridOperator.membership(node, context), GridDefinition.read(node.canonicalConfig()),
          age(node.canonicalConfig()));
    }
  }

  private static long age(ConfigView config) {
    long value = config.field(AGE).present() ? GridDefinition.number(config, AGE) : 15_000;
    if (value < 1 || value > 86_400_000L) throw new IllegalArgumentException("GRID_ANCHOR_AGE_INVALID");
    return value;
  }

  private static final class Filler extends GridOperator {
    private final GridMembership members;
    private final GridDefinition grid;
    private final long maxAge;

    Filler(ResolvedNode node, OperatorContext context, GridMembership members, GridDefinition grid, long maxAge) {
      super(node, context);
      this.members = members;
      this.grid = grid;
      this.maxAge = maxAge;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      String device = GridRecords.key(event.entityKey());
      members.group(device);
      long at = GridRecords.checkSlot(grid, event.payload(), event.eventTime());
      if (!context.current().businessKey().equals(event.entityKey()) || !device.equals(GridRecords.text(event.payload(), "deviceId"))) {
        throw new IllegalArgumentException("GRID_FILL_DEVICE_KEY_MISMATCH");
      }
      var previous = (Int64Value) read(state(LAST));
      if (previous != null && previous.value() >= at) return;
      long expected = previous == null ? grid.start() : grid.following(previous.value());
      if (expected != at) throw new IllegalArgumentException("GRID_FILL_SLOT_GAP");

      var fields = new HashMap<>(event.payload().values());
      String status = GridRecords.text(event.payload(), "slotQuality");
      List<Identity> origins = event.quality().origins();
      if ("ORIGINAL".equals(status)) {
        var anchorId = new Identity(GridRecords.text(event.payload(), "anchorId"));
        if (!event.quality().flags().equals(java.util.Set.of("GOOD"))
            || !(fields.get("value") instanceof DecimalValue value) || !GridRecords.time(at).equals(fields.get("anchorTime"))) {
          throw new IllegalArgumentException("GRID_FILL_ORIGINAL_SLOT_INVALID");
        }
        state(ANCHOR).update(new ObjectValue(Map.of("id", new TextValue(anchorId.value()), "at", GridRecords.time(at), "value", value)));
      } else if ("MISSING".equals(status)) {
        status = hold(fields, at);
        if ("HOLD".equals(status)) origins = List.of(new Identity(((TextValue) fields.get("anchorId")).value()));
      } else {
        throw new IllegalArgumentException("GRID_FILL_SOURCE_SLOT_QUALITY_INVALID");
      }

      state(LAST).update(new Int64Value(at));
      fields.put("slotQuality", new TextValue(status));
      output.emit("out", GridRecords.output(GridRecords.FILLED, device, event.eventTime(), fields, status, origins));
    }

    private String hold(Map<String, PublicValue> fields, long at) {
      if ("BAD_MEASUREMENT".equals(((TextValue) fields.get("reason")).value())) return "MISSING";
      var anchor = (ObjectValue) read(state(ANCHOR));
      if (anchor == null) {
        fields.put("reason", new TextValue("NO_ORIGINAL_ANCHOR"));
        return "MISSING";
      }
      var originTime = (TimestampValue) anchor.values().get("at");
      long elapsed = Math.subtractExact(at, GridRecords.millis(originTime));
      if (elapsed >= maxAge) {
        fields.put("reason", new TextValue("ORIGINAL_ANCHOR_EXPIRED"));
        return "MISSING";
      }

      fields.put("value", anchor.values().get("value"));
      fields.put("anchorId", anchor.values().get("id"));
      fields.put("anchorTime", originTime);
      fields.put("reason", NullValue.INSTANCE);
      return "HOLD";
    }
  }
}
