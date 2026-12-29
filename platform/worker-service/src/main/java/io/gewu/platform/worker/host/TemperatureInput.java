package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.math.BigDecimal;
import java.util.*;

/** 窗口和告警只消费各自获权的单点快照。物理报文仍按原解析器展开，不从多角色快照生成新授权。 */
final class TemperatureInput {
  private TemperatureInput() {}

  private static AssetBindingSnapshot.BusinessReading resolve(AssetBindingSnapshot assets, Frame frame) {
    var point = assets.template();
    if (!"℃".equals(point.unit()) || point.type() != ValueType.Primitive.FLOAT64
        || !frame.points().equals(List.of(point.pointCode())))
      throw new IllegalArgumentException("TEMPERATURE_POINT_MISMATCH");

    var values = SourceReport.read(assets.stream(), frame).stream()
        .map(assets::resolve).flatMap(Optional::stream).toList();
    if (values.size() != 1) throw new IllegalArgumentException("TEMPERATURE_POINT_MISMATCH");
    return values.get(0);
  }

  static DataStreamContract.Reading alarm(AssetBindingSnapshot assets, Frame frame) {
    if (!assets.ref().groupId().equals(frame.subject())) throw new IllegalArgumentException("ALARM_POINT_MISMATCH");
    return resolve(assets, frame).reading();
  }

  static EventRecord window(AssetBindingSnapshot assets, Frame frame, Identity domain) {
    var input = resolve(assets, frame);
    if (!input.assetId().equals(frame.subject()) || !(input.reading().value() instanceof Float64Value number))
      throw new IllegalArgumentException("WINDOW_READING_REQUIRED");

    var sample = RuntimeIdentities.sampling(frame.sample(), domain, List.of());
    var at = input.reading().timestampMillis();
    // 源契约仅有六位小数，超精度不得在接管时隐式舍入。
    BigDecimal temperature;
    try { temperature = BigDecimal.valueOf(number.value()).setScale(6); }
    catch (ArithmeticException invalid) { throw new IllegalArgumentException("WINDOW_READING_PRECISION", invalid); }
    var fields = new ObjectValue(Map.of("sampleId", new TextValue(sample.sampleGroupId().value()),
        "value", new DecimalValue(temperature),
        "validUntil", new Int64Value(frame.reading().expiresAtMillis())));
    var output = new OutputRecord("windowReading", new TextValue(frame.subject().value()),
        new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1_000_000),
        fields, new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    return new EventRecord(sample.triggerId(), output, Map.of());
  }
}
