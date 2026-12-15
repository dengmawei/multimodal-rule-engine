package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;

import static io.gewu.examples.grid.GridRecords.required;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 只接纳恰好处于网格时刻的原测量，按已封闭的设备进度产生明确槽。 */
public final class GridSample {
  private static final String CURSOR = "next-grid-time";
  private static final String MEASUREMENT = "pending-grid-measurement";
  private static final ValueType.ObjectType SAMPLE = new ValueType.ObjectType(Map.of(
      "sourceId", required(STRING), "usable", required(BOOLEAN),
      "value", required(new ValueType.NullableType(GridRecords.TEMPERATURE))));

  private GridSample() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.MEASUREMENT, GridRecords.SLOT, GridRecords.DEVICE, true, true, Map.of()); }

    @Override List<StateDescriptor> states(ResolveContext context) {
      return List.of(GridOperator.state(context.nodeId(), CURSOR, GridRecords.DEVICE, INT64, null, 64),
          GridOperator.state(context.nodeId(), MEASUREMENT, GridRecords.DEVICE, SAMPLE, INT64, 512));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new Sampler(node, context, GridOperator.membership(node, context), GridDefinition.read(node.canonicalConfig()));
    }
  }

  private static final class Sampler extends GridOperator implements WatermarkAware {
    private final GridMembership members;
    private final GridDefinition grid;

    Sampler(ResolvedNode node, OperatorContext context, GridMembership members, GridDefinition grid) {
      super(node, context);
      this.members = members;
      this.grid = grid;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      device(event.entityKey());
      long at = GridRecords.millis(event.eventTime());
      if (!grid.contains(at)) return;
      if (at < cursor()) throw new IllegalArgumentException("GRID_MEASUREMENT_AT_SETTLED_SLOT");

      boolean good = event.quality().flags().equals(java.util.Set.of("GOOD"))
          && event.payload().values().get("value") instanceof DecimalValue;
      String source = event.eventId().value();
      var next = new ObjectValue(Map.of("sourceId", new TextValue(source), "usable", new BooleanValue(good),
          "value", good ? event.payload().values().get("value") : NullValue.INSTANCE));
      var sample = state(MEASUREMENT).inNamespace(new Int64Value(at));

      // 同设备同刻以原事件身份的字节序末条裁决，乱序重放给出相同结果。
      if (read(sample) instanceof ObjectValue existing) {
        int order = source.compareTo(GridRecords.text(existing, "sourceId"));
        if (order == 0 && !next.equals(existing)) throw new IllegalArgumentException("GRID_SAMPLE_ID_CONTENT_CONFLICT");
        if (order <= 0) return;
      }
      sample.update(next);
    }

    @Override public void onWatermark(WatermarkEvent watermark, OutputCollector output) {
      String device = device(context.current().businessKey());
      long upper = GridRecords.millis(watermark.terminal() ? watermark.analysisEnd() : watermark.watermark());
      if (watermark.terminal() && upper != grid.end()) throw new IllegalArgumentException("GRID_ANALYSIS_HORIZON_MISMATCH");

      // W 只封闭 t<W。即使没接到该设备的数据，宿主已初始化的设备 Unit 也会从网格起点产生缺失槽。
      long at = cursor();
      long next = at;
      while (next < Math.min(upper, grid.end())) {
        var handle = state(MEASUREMENT).inNamespace(new Int64Value(next));
        var selected = (ObjectValue) read(handle);
        emit(device, next, selected, watermark, output);
        handle.clear();
        next = grid.following(next);
      }
      if (at != next) state(CURSOR).update(new Int64Value(next));
    }

    private long cursor() {
      var saved = read(state(CURSOR));
      return saved instanceof Int64Value value ? value.value() : grid.start();
    }

    private String device(PublicValue value) {
      if (!context.current().businessKey().equals(value)) throw new IllegalArgumentException("GRID_DEVICE_KEY_MISMATCH");
      String key = GridRecords.key(value);
      members.group(key);
      return key;
    }

    private void emit(String device, long at, ObjectValue sample, WatermarkEvent watermark, OutputCollector output) {
      boolean valid = sample != null && ((BooleanValue) sample.values().get("usable")).value();
      var origin = sample == null ? List.<Identity>of() : List.of(new Identity(GridRecords.text(sample, "sourceId")));
      var time = GridRecords.time(at);
      var status = valid ? "ORIGINAL" : "MISSING";
      var fields = Map.<String, PublicValue>of(
          "slotId", new TextValue(GridRecords.id("slot", grid.id(), device, at)), "gridId", new TextValue(grid.id()),
          "deviceId", new TextValue(device), "gridTime", time, "slotQuality", new TextValue(status),
          "value", valid ? sample.values().get("value") : NullValue.INSTANCE,
          "anchorId", valid ? new TextValue(origin.get(0).value()) : NullValue.INSTANCE,
          "anchorTime", valid ? time : NullValue.INSTANCE,
          "reason", valid ? NullValue.INSTANCE : new TextValue(sample == null ? "NO_EXACT_SAMPLE" : "BAD_MEASUREMENT"));
      var publication = watermark.terminal() ? watermark.publicationTime() : time;
      output.emit("out", GridRecords.output(GridRecords.SLOT, device, publication, fields, status, origin));
    }
  }
}
