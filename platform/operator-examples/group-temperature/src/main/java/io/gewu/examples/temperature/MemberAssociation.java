package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePlanner.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.time.*;
import java.util.*;

/** 状态由宿主按组隔离。只在当前回调读取两个已授权的成员，不扫描其他键。 */
public final class MemberAssociation implements Operator {
  public static final class Planner extends TemperaturePlanner {
    public Planner() { super("associate", "gewu.member.association"); }
  }

  public static final class Factory implements OperatorFactory {
    public Operator create(ResolvedNode node, OperatorContext context) {
      new Planner().verify(node, context);
      return new MemberAssociation(context, node.stateDescriptors().get(0));
    }
  }

  private final OperatorContext context;
  private final StateDescriptor descriptor;
  private final TextValue group;
  private final List<PublicValue> members;
  private final ObjectValue points;
  private final String path;
  private StateAccess.MapState state;

  private MemberAssociation(OperatorContext context, StateDescriptor descriptor) {
    this.context = context;
    this.descriptor = descriptor;
    var config = context.config().value();
    group = new TextValue(text(config, "groupId"));
    members = list(config, "members");
    var relation = context.resources().get(new Identity(group.value())).description();
    points = (ObjectValue) relation.field("points").value();
    path = text(relation, "fieldPath");
  }

  public void open() { state = context.state().map(descriptor); }
  public void close() { state = null; }

  public void onEvent(InputEvent input, OutputCollector output) {
    var event = input.event();
    var fields = event.payload();
    var asset = (TextValue) event.entityKey();
    require(input.inputPortId().equals("sample") && event.recordKind().equals("reading")
        && group.equals(context.current().businessKey()) && group.equals(fields.field("groupId").value())
        && members.contains(asset) && asset.equals(fields.field("assetId").value())
        && points.field(asset.value()).value().equals(fields.field("businessPointId").value())
        && path.equals(text(fields, "subItem")));

    var item = new HashMap<>(fields.values());
    item.remove("groupId");
    item.put("sampleTime", event.eventTime());
    var next = new ObjectValue(item);
    var prior = state.get(asset);
    if (prior.present()) {
      var old = (ObjectValue) prior.value();
      // 同一成员在一个有序来源分区内以位置推进。更早的位置重放不能覆盖新样本。
      require(old.field("partition").value().equals(next.field("partition").value()));
      long position = ((Int64Value) next.field("position").value()).value();
      long previous = ((Int64Value) old.field("position").value()).value();
      if (position == previous) require(old.equals(next));
      if (position <= previous) return;
    }
    state.put(asset, next);

    var complete = new ArrayList<PublicValue>();
    for (var member : members) {
      var current = state.get(member);
      if (!current.present()) return;
      var value = (ObjectValue) current.value();
      var sampled = (TimestampValue) value.field("sampleTime").value();
      var age = Duration.between(instant(sampled), instant(event.eventTime()));
      if (age.isNegative() || age.compareTo(Duration.ofSeconds(15)) >= 0) return;
      complete.add(value);
    }
    output.emit("members", new OutputRecord("complete-set", group, event.eventTime(),
        new ObjectValue(Map.of("groupId", group, "members", new ListValue(complete))),
        Quality.unknown(), new RecordChange.Append()));
  }

  private static Instant instant(TimestampValue value) {
    require(value.nanoAdjustment() % 1_000_000 == 0);
    return Instant.ofEpochSecond(value.epochSeconds(), value.nanoAdjustment());
  }
}
