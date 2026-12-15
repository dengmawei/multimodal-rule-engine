package io.gewu.platform.contracts;

import static io.gewu.platform.contracts.ValueType.Primitive.STRING;
import static io.gewu.platform.contracts.ValueType.Primitive.TIMESTAMP;

import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 半开业务区间及同键覆盖边界的联合事件。eventTime 表达发布时间。 */
public final class IntervalCoverageContract {
  public static final String QUANTITY_INTERVAL = "quantityInterval";
  public static final String MODE_INTERVAL = "modeInterval";
  public static final String COVERAGE_BOUNDARY = "coverageBoundary";
  public static final Identity ID = new Identity("interval-coverage-v1");
  public static final ValueType.DecimalType QUANTITY_TYPE = new ValueType.DecimalType(30, 6);
  private static final EventContract CONTRACT = new EventContract(ID, Set.of(QUANTITY_INTERVAL, COVERAGE_BOUNDARY),
      Map.of("coverageDomain", field(STRING)),
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key")),
      new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
          Map.of("intervalStart", "start", "intervalEnd", "end", "closedThrough", "closedThrough")),
      new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
      Set.of("GOOD", "UNKNOWN"), Map.of(
          QUANTITY_INTERVAL, Map.of("intervalId", field(STRING), "start", field(TIMESTAMP), "end", field(TIMESTAMP),
              "quality", field(STRING), "quantity", field(new ValueType.NullableType(QUANTITY_TYPE)),
              "unit", field(STRING), "reason", field(new ValueType.NullableType(STRING))),
          COVERAGE_BOUNDARY, Map.of("closedThrough", field(TIMESTAMP))));
  private static final EventContract MODE_CONTRACT = new EventContract(new Identity("mode-coverage-v1"),
      Set.of(MODE_INTERVAL, COVERAGE_BOUNDARY), CONTRACT.fields(), CONTRACT.keySemantics(), CONTRACT.timeSemantics(),
      CONTRACT.changeSemantics(), CONTRACT.qualityCodes(), Map.of(
          MODE_INTERVAL, Map.of("intervalId", field(STRING), "start", field(TIMESTAMP), "end", field(TIMESTAMP),
              "mode", field(STRING)),
          COVERAGE_BOUNDARY, CONTRACT.recordKindFields().get(COVERAGE_BOUNDARY)));

  private IntervalCoverageContract() {}

  public static EventContract contract() { return CONTRACT; }

  public static boolean matches(EventContract candidate) { return CONTRACT.equals(candidate); }

  public static EventContract modeContract() { return MODE_CONTRACT; }

  public static boolean matchesMode(EventContract candidate) { return MODE_CONTRACT.equals(candidate); }

  public enum Certainty { KNOWN, UNKNOWN }

  public enum Mode { IDLE, RUNNING, UNKNOWN, FAULT }

  /** 一个设备在不同 coverageDomain 下的解释进度各自独立。 */
  public record Address(Identity device, Identity coverageDomain) {
    public Address {
      Objects.requireNonNull(device);
      Objects.requireNonNull(coverageDomain);
    }
  }

  public sealed interface Entry permits Span, CoverageBoundary {
    Address address();
    TimestampValue publicationTime();
  }

  public sealed interface Span extends Entry permits QuantityInterval, ModeInterval {
    TimestampValue start();
    TimestampValue end();
  }

  public record QuantityInterval(Address address, TimestampValue publicationTime, Identity intervalId,
      TimestampValue start, TimestampValue end, Certainty certainty, BigDecimal quantity, String unit, String reason)
      implements Span {
    public QuantityInterval {
      Objects.requireNonNull(address);
      Objects.requireNonNull(intervalId);
      Objects.requireNonNull(certainty);
      Checks.text(unit, "interval unit");
      millis(start);
      millis(end);
      millis(publicationTime);
      if (!before(start, end) || before(publicationTime, end)) {
        throw invalid("INTERVAL_COVERAGE_TIME_INVALID");
      }
      if (certainty == Certainty.KNOWN) {
        if (quantity == null || quantity.signum() < 0 || quantity.precision() > QUANTITY_TYPE.precision()
            || quantity.scale() != QUANTITY_TYPE.scale() || reason != null) {
          throw invalid("INTERVAL_KNOWN_QUANTITY_INVALID");
        }
      } else if (quantity != null || reason == null || reason.isBlank()) {
        throw invalid("INTERVAL_UNKNOWN_QUANTITY_INVALID");
      }
    }
  }

  /** 工况是区间分类。UNKNOWN 仍占用这段时间，时长由两个边界精确计算。 */
  public record ModeInterval(Address address, TimestampValue publicationTime, Identity intervalId,
      TimestampValue start, TimestampValue end, Mode mode) implements Span {
    public ModeInterval {
      Objects.requireNonNull(address);
      Objects.requireNonNull(intervalId);
      Objects.requireNonNull(mode);
      millis(start);
      millis(end);
      millis(publicationTime);
      if (!before(start, end) || before(publicationTime, end)) {
        throw invalid("INTERVAL_COVERAGE_TIME_INVALID");
      }
      Math.subtractExact(end.instant().toEpochMilli(), start.instant().toEpochMilli());
    }

    public long durationMillis() {
      return Math.subtractExact(end.instant().toEpochMilli(), start.instant().toEpochMilli());
    }
  }

  public record CoverageBoundary(Address address, TimestampValue publicationTime, TimestampValue closedThrough)
      implements Entry {
    public CoverageBoundary {
      Objects.requireNonNull(address);
      millis(publicationTime);
      millis(closedThrough);
      if (before(publicationTime, closedThrough)) throw invalid("INTERVAL_COVERAGE_TIME_INVALID");
    }
  }

  /** 解析同一个公开信封中的选定分支，并校验未知量和业务时间语义。 */
  public static Entry read(EventRecord record) {
    return read(record, CONTRACT);
  }

  public static Entry readMode(EventRecord record) {
    return read(record, MODE_CONTRACT);
  }

  private static Entry read(EventRecord record, EventContract contract) {
    var fields = contract.fieldsFor(record.recordKind());
    var values = record.payload().values();
    if (!fields.keySet().equals(values.keySet()) || !(record.change() instanceof RecordChange.Append)
        || !(record.entityKey() instanceof TextValue device)) {
      throw invalid("INTERVAL_COVERAGE_RECORD_INVALID");
    }
    var address = new Address(new Identity(device.value()), new Identity(text(values, "coverageDomain")));
    if (COVERAGE_BOUNDARY.equals(record.recordKind())) {
      requireQuality(record, "GOOD");
      return new CoverageBoundary(address, record.eventTime(), timestamp(values, "closedThrough"));
    }

    if (MODE_INTERVAL.equals(record.recordKind())) {
      var mode = Mode.valueOf(text(values, "mode"));
      requireQuality(record, mode == Mode.UNKNOWN ? "UNKNOWN" : "GOOD");
      return new ModeInterval(address, record.eventTime(), new Identity(text(values, "intervalId")),
          timestamp(values, "start"), timestamp(values, "end"), mode);
    }

    var certainty = Certainty.valueOf(text(values, "quality"));
    requireQuality(record, certainty == Certainty.KNOWN ? "GOOD" : "UNKNOWN");
    var amount = values.get("quantity");
    if (!(amount instanceof DecimalValue) && amount != NullValue.INSTANCE) throw invalid("INTERVAL_QUANTITY_TYPE_INVALID");
    BigDecimal quantity = amount instanceof DecimalValue value ? value.value() : null;
    String reason = values.get("reason") == NullValue.INSTANCE ? null : text(values, "reason");
    return new QuantityInterval(address, record.eventTime(), new Identity(text(values, "intervalId")),
        timestamp(values, "start"), timestamp(values, "end"), certainty, quantity, text(values, "unit"), reason);
  }

  /** 经传输或业务身份去重后，用已解释区间推进前沿。W 不参与覆盖裁决。 */
  public record Prefix(TimestampValue horizon, TimestampValue explainedThrough, TimestampValue closedThrough,
      Address address) {
    public Prefix(TimestampValue start, TimestampValue horizon) {
      this(horizon, start, start, null);
      if (!before(start, horizon)) throw invalid("INTERVAL_COVERAGE_RANGE_INVALID");
    }

    public Prefix {
      millis(horizon);
      millis(explainedThrough);
      millis(closedThrough);
      if (before(explainedThrough, closedThrough) || before(horizon, explainedThrough)) {
        throw invalid("INTERVAL_COVERAGE_PREFIX_INVALID");
      }
    }

    public Prefix accept(Entry entry) {
      if (address != null && !address.equals(entry.address())) throw invalid("INTERVAL_COVERAGE_DOMAIN_MISMATCH");
      if (entry instanceof Span interval) {
        if (!explainedThrough.equals(interval.start()) || before(horizon, interval.end())) {
          throw invalid("INTERVAL_EXPLANATION_GAP_OR_OVERLAP");
        }
        return new Prefix(horizon, interval.end(), closedThrough, entry.address());
      }

      var boundary = (CoverageBoundary) entry;
      if (before(boundary.closedThrough(), closedThrough) || before(explainedThrough, boundary.closedThrough())) {
        throw invalid("INTERVAL_COVERAGE_WITHOUT_EXPLANATION");
      }
      return new Prefix(horizon, explainedThrough, boundary.closedThrough(), entry.address());
    }
  }

  private static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  private static TimestampValue timestamp(Map<String, PublicValue> values, String key) {
    if (values.get(key) instanceof TimestampValue value) return value;
    throw invalid("INTERVAL_COVERAGE_TIME_REQUIRED");
  }

  private static String text(Map<String, PublicValue> values, String key) {
    if (values.get(key) instanceof TextValue value) return value.value();
    throw invalid("INTERVAL_COVERAGE_TEXT_REQUIRED");
  }

  private static void requireQuality(EventRecord record, String flag) {
    if (!record.quality().flags().equals(Set.of(flag))) throw invalid("INTERVAL_COVERAGE_QUALITY_MISMATCH");
  }

  private static void millis(TimestampValue value) {
    if (value == null || value.nanoAdjustment() % 1_000_000 != 0) {
      throw invalid("INTERVAL_COVERAGE_MILLISECOND_TIME_REQUIRED");
    }
    value.instant().toEpochMilli();
  }

  private static boolean before(TimestampValue first, TimestampValue second) {
    return first.instant().isBefore(second.instant());
  }

  private static IllegalArgumentException invalid(String code) { return new IllegalArgumentException(code); }
}
