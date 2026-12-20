package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePlanner.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.time.Instant;
import java.util.*;

/** 只展开已绑定的测点。来源位置和字段路径由接入契约提供，不能用温度或时间代替采样身份。 */
public final class PointSource {
  public static final class Planner extends TemperaturePlanner {
    public Planner() { super("input", "gewu.point.input"); }
  }

  public static final class Factory implements OperatorFactory {
    public Operator create(ResolvedNode node, OperatorContext context) {
      new Planner().verify(node, context);
      var relation = context.resources().get(node.fixedDependencies().keySet().iterator().next());
      return new PointInput() {
        public void open() {}
        public void close() {}

        public void onReading(DataStreamContract.Reading reading, AssetBindingSnapshot snapshot, OutputCollector output) {
          require(PointResources.relation(snapshot, relation.permittedActions()).equals(relation));
          snapshot.resolve(reading).ifPresent(sample -> {
            var asset = new TextValue(sample.assetId().value());
            var time = Instant.ofEpochMilli(reading.timestampMillis());
            var fields = new ObjectValue(Map.of("groupId", new TextValue(snapshot.ref().groupId().value()),
                "assetId", asset, "businessPointId", new TextValue(sample.binding().businessPointId().value()),
                "subItem", new TextValue(reading.sampleId().subItem()), "temperature", reading.value(),
                "partition", new Int32Value(reading.source().partition()), "position", new Int64Value(reading.source().position())));
            output.emit("reading", new OutputRecord("reading", asset,
                new TimestampValue(time.getEpochSecond(), time.getNano()), fields, Quality.unknown(), new RecordChange.Append()));
          });
        }
      };
    }
  }
}
