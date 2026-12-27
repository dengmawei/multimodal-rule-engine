package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 相邻实测的带符号变化。速率按实际毫秒折算到每分钟，不延长任何样本的有效期。 */
public final class TimeChange extends AdjacentMeasurements {
  public static final class Planner extends ChangePlanner {
    public Planner() { super(false); }
    @Override void validate(ObjectValue config) {}

    @Override EventContract outputContract(ObjectValue config) {
      String unit = string(config, "unit");
      String difference = Set.of("℃", "°C", "degC").contains(unit) ? "K" : unit;
      return contract("timeChange", Map.ofEntries(
          Map.entry("field", field(STRING)), Map.entry("previousSample", field(OPTIONAL_TEXT)),
          Map.entry("sampleId", field(STRING)), Map.entry("start", field(new ValueType.NullableType(TIMESTAMP))),
          Map.entry("end", field(TIMESTAMP)), Map.entry("elapsedMillis", field(OPTIONAL_LONG)),
          Map.entry("previous", new EventContract.Field(OPTIONAL_NUMBER, true, unit, null)),
          Map.entry("current", new EventContract.Field(OPTIONAL_NUMBER, true, unit, null)),
          Map.entry("delta", new EventContract.Field(OPTIONAL_NUMBER, true, difference, "SIGNED_CHANGE")),
          Map.entry("rate", new EventContract.Field(OPTIONAL_NUMBER, true, difference + "/min", "INTERVAL_RATE")),
          Map.entry("reason", field(OPTIONAL_TEXT))), Set.of("GOOD", "UNKNOWN"));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public TimeChange create(ResolvedNode node, OperatorContext context) {
      return new TimeChange(node, context);
    }
  }

  private TimeChange(ResolvedNode node, OperatorContext context) { super(node, context, false); }

  @Override Reading explain(PublicValue key, Reading left, Reading right, long publication, OutputCollector out) {
    long duration = left == null ? 0 : Math.subtractExact(right.at(), left.at());
    String reason = null;
    if (!right.valid()) reason = right.status();
    else if (left == null) reason = "BASELINE";
    else if (!left.valid()) reason = "REBUILD";
    else if (duration > maxGap) reason = "GAP_EXCEEDED";

    BigDecimal delta = null;
    BigDecimal rate = null;
    if (reason == null) {
      delta = right.value().subtract(left.value());
      rate = delta.multiply(BigDecimal.valueOf(60_000))
          .divide(BigDecimal.valueOf(duration), NUMBER.scale(), RoundingMode.HALF_UP);
    }

    var fields = new HashMap<String, PublicValue>();
    fields.put("field", right.data().values().get("field"));
    fields.put("previousSample", left == null ? NullValue.INSTANCE : text(left.id()));
    fields.put("sampleId", text(right.id()));
    fields.put("start", left == null ? NullValue.INSTANCE : stamp(left.at()));
    fields.put("end", stamp(right.at()));
    fields.put("elapsedMillis", left == null ? NullValue.INSTANCE : new Int64Value(duration));
    fields.put("previous", left == null || !left.valid() ? NullValue.INSTANCE : decimal(left.value()));
    fields.put("current", right.valid() ? decimal(right.value()) : NullValue.INSTANCE);
    fields.put("delta", decimal(delta));
    fields.put("rate", decimal(rate));
    fields.put("reason", reason == null ? NullValue.INSTANCE : text(reason));
    out.emit("out", output("timeChange", key, publication, fields, reason == null ? "GOOD" : "UNKNOWN"));
    return right;
  }
}
