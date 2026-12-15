package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.gewu.platform.contracts.ValueType.Primitive.INT64;

/** 组成员在同一 gridTime 汇合。显式缺失槽是已到达成员的事实，保留在结果内。 */
public final class AlignedJoin {
  private static final String PENDING = "pending-grid-members";
  private static final String COMPLETE = "last-group-grid-time";

  private AlignedJoin() {}

  public static final class Planner extends GridPlanner {
    public Planner() { super(GridRecords.RELATED, GridRecords.GROUP_POINT, GridRecords.GROUP, true, false, Map.of()); }

    @Override List<StateDescriptor> states(ResolveContext context) {
      return List.of(GridOperator.state(context.nodeId(), PENDING, GridRecords.GROUP,
              new ValueType.ArrayType(GridRecords.MEMBER), INT64, 2_048),
          GridOperator.state(context.nodeId(), COMPLETE, GridRecords.GROUP, INT64, null, 64));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      return new Join(node, context, GridOperator.membership(node, context), GridDefinition.read(node.canonicalConfig()));
    }
  }

  private static final class Join extends GridOperator {
    private final GridMembership roster;
    private final GridDefinition grid;

    Join(ResolvedNode node, OperatorContext context, GridMembership roster, GridDefinition grid) {
      super(node, context);
      this.roster = roster;
      this.grid = grid;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      String group = GridRecords.key(event.entityKey());
      String device = GridRecords.text(event.payload(), "deviceId");
      long at = GridRecords.checkSlot(grid, event.payload(), event.eventTime());
      if (!context.current().businessKey().equals(event.entityKey()) || !group.equals(roster.group(device))
          || !group.equals(GridRecords.text(event.payload(), "groupId"))) {
        throw new IllegalArgumentException("GRID_GROUP_MEMBERSHIP_MISMATCH");
      }

      var previous = (Int64Value) read(state(COMPLETE));
      if (previous != null && previous.value() >= at) return;
      var slot = new TreeMap<>(event.payload().values());
      slot.remove("groupId");
      var wrapper = new ObjectValue(Map.of("slot", new ObjectValue(slot), "publication", event.eventTime()));
      var pending = state(PENDING).inNamespace(new Int64Value(at));
      var members = new TreeMap<String, ObjectValue>();
      if (read(pending) instanceof ListValue existing) {
        for (var value : existing.values()) {
          var member = (ObjectValue) value;
          members.put(GridRecords.text(slot(member), "deviceId"), member);
        }
      }
      var duplicate = members.putIfAbsent(device, wrapper);
      if (duplicate != null) {
        if (!slot(duplicate).equals(slot(wrapper))) throw new IllegalArgumentException("GRID_MEMBER_SLOT_CONTENT_CONFLICT");
        return;
      }

      var expectedMembers = roster.devicesByGroup().get(group);
      if (members.size() < expectedMembers.size()) {
        pending.update(new ListValue(new ArrayList<>(members.values())));
        return;
      }
      // 每个设备在专属 FORWARD Lane 内按网格顺序供给。缺少前一个机组槽说明输入责任未按序生效。
      long expectedTime = previous == null ? grid.start() : grid.following(previous.value());
      if (expectedTime != at) throw new IllegalArgumentException("GRID_GROUP_SLOT_GAP");

      var ordered = expectedMembers.stream().map(members::get).toList();
      var slots = ordered.stream().map(Join::slot).toList();
      var publication = ordered.stream().map(value -> (TimestampValue) value.values().get("publication"))
          .max(java.util.Comparator.comparing(TimestampValue::instant)).orElseThrow();
      var watermark = context.current().watermark();
      if (watermark != null && watermark.instant().isAfter(publication.instant())) publication = watermark;
      boolean complete = slots.stream().noneMatch(member -> "MISSING".equals(GridRecords.text(member, "slotQuality")));
      boolean synthetic = slots.stream().anyMatch(member -> "HOLD".equals(GridRecords.text(member, "slotQuality")));
      String status = complete ? synthetic ? "HOLD" : "ORIGINAL" : "MISSING";
      var origins = slots.stream().map(member -> member.values().get("anchorId")).filter(TextValue.class::isInstance)
          .map(TextValue.class::cast).map(value -> new Identity(value.value())).distinct().toList();
      var fields = Map.<String, PublicValue>of("resultId", new TextValue(GridRecords.id("group-slot", grid.id(), group, at)),
          "gridId", new TextValue(grid.id()), "gridTime", GridRecords.time(at), "groupId", new TextValue(group),
          "members", new ListValue(new ArrayList<>(slots)), "membersComplete", new BooleanValue(complete));

      pending.clear();
      state(COMPLETE).update(new Int64Value(at));
      output.emit("out", GridRecords.output(GridRecords.GROUP_POINT, group, publication, fields, status, origins));
    }

    private static ObjectValue slot(ObjectValue member) { return (ObjectValue) member.values().get("slot"); }
  }
}
