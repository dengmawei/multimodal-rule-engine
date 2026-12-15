package io.gewu.examples.metershift;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract.Address;
import io.gewu.platform.contracts.IntervalCoverageContract.CoverageBoundary;
import io.gewu.platform.contracts.IntervalCoverageContract.QuantityInterval;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.platform.contracts.IntervalCoverageContract.COVERAGE_BOUNDARY;
import static io.gewu.platform.contracts.IntervalCoverageContract.QUANTITY_INTERVAL;

final class MeterRecords {
  private MeterRecords() {}

  static TimestampValue time(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  static long millis(TimestampValue time) {
    if (time.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("METER_TIME_PRECISION_INVALID");
    return time.instant().toEpochMilli();
  }

  static ObjectValue object(Map<String, PublicValue> fields) {
    return new ObjectValue(fields);
  }

  static TextValue text(String value) {
    return new TextValue(value);
  }

  static PublicValue decimal(BigDecimal value) {
    return value == null ? NullValue.INSTANCE : new DecimalValue(value.setScale(6));
  }

  static BigDecimal amount(ObjectValue object, String field) {
    return object.values().get(field) instanceof DecimalValue value ? value.value() : null;
  }

  static String string(ObjectValue object, String field) {
    return ((TextValue) object.values().get(field)).value();
  }

  static long number(ObjectValue object, String field) {
    return ((Int64Value) object.values().get(field)).value();
  }

  static List<PublicValue> list(ObjectValue object, String field) {
    return ((ListValue) object.values().get(field)).values();
  }

  static OutputRecord output(String kind, PublicValue key, TimestampValue publication, ObjectValue fields, String quality) {
    return new OutputRecord(kind, key, publication, fields,
        new Quality(Set.of(quality), null, List.of()), new RecordChange.Append());
  }

  static OutputRecord error(EventRecord record, String reason) {
    return error(record, record.eventId().value(), reason);
  }

  static OutputRecord error(EventRecord record, String originalId, String reason) {
    return output(MeterContracts.ERROR_KIND, record.entityKey(), record.eventTime(),
        object(Map.of("sourceEventId", text(originalId), "reason", text(reason))), "BAD");
  }

  static OutputRecord interval(QuantityInterval value) {
    return output(QUANTITY_INTERVAL, text(value.address().device().value()), value.publicationTime(), object(Map.of(
        "coverageDomain", text(value.address().coverageDomain().value()), "intervalId", text(value.intervalId().value()),
        "start", value.start(), "end", value.end(), "quality", text(value.certainty().name()),
        "quantity", decimal(value.quantity()), "unit", text(value.unit()),
        "reason", value.reason() == null ? NullValue.INSTANCE : text(value.reason()))),
        value.quantity() == null ? "UNKNOWN" : "GOOD");
  }

  static OutputRecord boundary(CoverageBoundary value) {
    return output(COVERAGE_BOUNDARY, text(value.address().device().value()), value.publicationTime(), object(Map.of(
        "coverageDomain", text(value.address().coverageDomain().value()), "closedThrough", value.closedThrough())), "GOOD");
  }

  static Identity intervalId(Address address, long start, long end) {
    // 包摘要、Worker 代次、处理时间及路由原序号均不参与业务区间身份。
    String identity = address.device().value() + "\n" + address.coverageDomain().value() + "\n" + start + "\n" + end;
    var digest = PackageDigest.ofBytes(identity.getBytes(StandardCharsets.UTF_8));
    return new Identity("interval-" + digest.value().substring(7));
  }
}
