package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningFingerprint;
import java.math.*;
import java.util.*;

/** 机组采集契约。宿主按真实接管顺序逐条更新每泵最新原件，不能把客户端提交的均值当作成员证据。 */
public final class GroupTemperatureSnapshot {
  private GroupTemperatureSnapshot() {}

  public static EventContract contract() {
    var string = new EventContract.Field(ValueType.Primitive.STRING, true, null, null);
    var time = new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null);
    return new EventContract(new Identity("group-temperature-snapshot"), Set.of("group-temperature-snapshot"),
        Map.of("groupId", string, "effectiveTime", time, "membersVersion", string, "validUntil", time,
            "membersComplete", new EventContract.Field(ValueType.Primitive.BOOLEAN, true, null, null),
            "meanTemperature", new EventContract.Field(new ValueType.NullableType(
                new ValueType.DecimalType(24, 6)), true, "Cel", null)),
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("groupId"), true),
        Set.of("GOOD", "UNKNOWN"));
  }

  public static void requireSource(AssetBindingSnapshot assets) {
    if (!assets.template().unit().equals("℃") || assets.template().type() != ValueType.Primitive.FLOAT64
        || assets.members().isEmpty()) throw new IllegalArgumentException("ALARM_TEMPERATURE_REQUIRED");
  }

  private static TimestampValue time(long millis) {
    return new TimestampValue(Math.floorDiv(millis, 1000), Math.floorMod(millis, 1000) * 1_000_000);
  }

  /** latest 来自已接管的每泵单条原始读数，含本次输入。有效期右端不含，缺员时明确输出 UNKNOWN。 */
  public static EventRecord capture(AssetBindingSnapshot assets, Collection<Reading> latest,
                                    long atMillis, long validMillis, long revision) {
    requireSource(assets);
    if (validMillis <= 0 || revision <= 0) throw new IllegalArgumentException("ALARM_SAMPLE_INVALID");
    var seen = new TreeMap<String, String>();
    var total = BigDecimal.ZERO;
    int valid = 0;
    boolean current = false;
    long until = Math.addExact(atMillis, validMillis);
    for (var reading : latest) {
      var input = assets.resolve(reading).orElseThrow(() -> new IllegalArgumentException("ALARM_POINT_MISMATCH"));
      var source = reading.source();
      var member = input.assetId().value();
      if (seen.put(member, source.partition() + "/" + source.position()) != null
          || reading.timestampMillis() > atMillis || !(reading.value() instanceof Float64Value number))
        throw new IllegalArgumentException("ALARM_SAMPLE_INVALID");
      current |= reading.timestampMillis() == atMillis;
      long expiry = Math.addExact(reading.timestampMillis(), validMillis);
      if (expiry <= atMillis) continue;
      valid++;
      until = Math.min(until, expiry);
      total = total.add(BigDecimal.valueOf(number.value()));
    }
    if (!current) throw new IllegalArgumentException("ALARM_CURRENT_READING_REQUIRED");

    var group = assets.ref().groupId();
    var version = assets.ref().contentDigest();
    boolean complete = valid == assets.members().size();
    PublicValue mean = NullValue.INSTANCE;
    if (complete) {
      var value = total.divide(BigDecimal.valueOf(valid), 6, RoundingMode.HALF_UP);
      if (value.precision() > 24) throw new IllegalArgumentException("ALARM_MEAN_OVERFLOW");
      mean = new DecimalValue(value);
    }
    var fields = new ObjectValue(Map.of("groupId", new TextValue(group.value()), "effectiveTime", time(atMillis),
        "membersVersion", new TextValue(version.value()), "membersComplete", new BooleanValue(complete),
        "validUntil", time(until), "meanTemperature", mean));
    var output = new OutputRecord("group-temperature-snapshot", new TextValue(group.value()), time(atMillis),
        fields, complete ? new Quality(Set.of("GOOD"), null, List.of()) : Quality.unknown(),
        new RecordChange.Upsert(group, new Revision(Long.toString(revision))));
    var identity = PlanningFingerprint.of("alarm-snapshot-v1", List.of(version, seen, revision));
    return new EventRecord(new Identity(identity.value()), output, Map.of());
  }
}
