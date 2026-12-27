package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningFingerprint;
import java.math.BigDecimal;
import java.util.*;

/** 表底数值与连续性证据必须出自同一条已接管的完整原报。业务键使用冻结的业务测点，不使用物理设备名。 */
public final class MeterSource {
  private MeterSource() {}

  public static void requireSource(AssetBindingSnapshot assets) {
    var fields = new HashMap<String, ValueType>();
    assets.stream().fields().forEach(f -> fields.put(f.pointCode().value(), f.type()));
    if (!assets.template().unit().equals("kWh") || !assets.template().pointCode().value().equals("reading")
        || !fields.equals(Map.of("reading", ValueType.Primitive.FLOAT64, "sampleId", ValueType.Primitive.STRING,
            "meter", ValueType.Primitive.STRING, "previousSample", ValueType.Primitive.STRING,
            "rollovers", ValueType.Primitive.INT64)))
      throw new IllegalArgumentException("METER_SOURCE_MISMATCH");
  }

  public static EventRecord capture(AssetBindingSnapshot assets, Collection<Reading> packet) {
    requireSource(assets);
    var fields = new HashMap<String, Reading>();
    if (packet.isEmpty()) throw new IllegalArgumentException("METER_PACKET_REQUIRED");
    var first = packet.iterator().next();
    for (var item : packet) {
      assets.stream().requireReading(item);
      if (!first.deviceId().equals(item.deviceId()) || !first.source().equals(item.source())
          || first.timestampMillis() != item.timestampMillis()
          || fields.put(item.field().pointCode().value(), item) != null)
        throw new IllegalArgumentException("METER_REPORT_MISMATCH");
    }
    if (fields.size() != assets.stream().fields().size()) throw new IllegalArgumentException("METER_PACKET_REQUIRED");
    var raw = fields.get("reading");
    var input = assets.resolve(raw).orElseThrow();
    var point = input.binding().businessPointId();
    var sample = (TextValue) fields.get("sampleId").value();
    var meter = (TextValue) fields.get("meter").value();
    var previous = (TextValue) fields.get("previousSample").value();
    var number = BigDecimal.valueOf(((Float64Value) raw.value()).value()).setScale(6);
    if (number.precision() > 30 || sample.value().isBlank()) throw new IllegalArgumentException("METER_READING_INVALID");

    // 初读没有前样本，换表未提供旧终值必须保留未知，绝不从下一次表底倒推。
    var values = new ObjectValue(Map.of("sampleId", sample, "field", new TextValue("reading"),
        "measured", new BooleanValue(true), "value", new DecimalValue(number),
        "generation", meter.value().isBlank() ? NullValue.INSTANCE : meter,
        "previousSample", previous.value().isBlank() ? NullValue.INSTANCE : previous,
        "rollovers", fields.get("rollovers").value(), "oldTerminal", NullValue.INSTANCE));
    long at = raw.timestampMillis();
    var timestamp = new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1_000_000);
    var event = new OutputRecord("counterReading", new TextValue(point.value()), timestamp,
        values, new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    var id = PlanningFingerprint.of("meter-source-v1", List.of(assets.ref().contentDigest(),
        raw.source().partition(), raw.source().position(), point));
    return new EventRecord(new Identity(id.value()), event, Map.of());
  }
}
