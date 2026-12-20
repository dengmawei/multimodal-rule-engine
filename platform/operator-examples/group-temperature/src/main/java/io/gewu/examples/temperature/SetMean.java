package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePlanner.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** v1 只接纳两个不同成员的完整集合，同值样本也分别参与计算。 */
public final class SetMean implements Operator {
  public static final class Planner extends TemperaturePlanner {
    public Planner() { super("mean", "gewu.set.mean"); }
  }

  public static final class Factory implements OperatorFactory {
    public Operator create(ResolvedNode node, OperatorContext context) {
      new Planner().verify(node, context);
      return new SetMean();
    }
  }

  public void open() {}
  public void close() {}

  public void onEvent(InputEvent input, OutputCollector output) {
    var event = input.event();
    var group = event.payload().field("groupId").value();
    var members = list(event.payload(), "members");
    require(input.inputPortId().equals("collection") && event.recordKind().equals("complete-set")
        && event.entityKey().equals(group) && members.size() == 2);
    var assets = new HashSet<String>();
    double mean = 0;
    for (var item : members) {
      var member = (ObjectValue) item;
      require(assets.add(text(member, "assetId")));
      mean += ((Float64Value) member.field("temperature").value()).value() / members.size();
    }
    output.emit("average", new OutputRecord("group-mean", group, event.eventTime(),
        new ObjectValue(Map.of("groupId", group, "memberCount", new Int32Value(assets.size()),
            "mean", new Float64Value(mean))), Quality.unknown(), new RecordChange.Append()));
  }
}
