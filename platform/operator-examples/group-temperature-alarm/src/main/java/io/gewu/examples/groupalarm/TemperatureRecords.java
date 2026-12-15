package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TemperatureRecords {
  enum Outcome { TRUE, FALSE, UNKNOWN }

  static final Quality GOOD = new Quality(Set.of("GOOD"), null, List.of());
  private static final Quality BAD = new Quality(Set.of("BAD"), null, List.of());

  private TemperatureRecords() {}

  static OutputRecord output(EventContract contract, PublicValue key, TimestampValue at, Map<String, PublicValue> fields,
      Quality quality, RecordChange change) {
    return new OutputRecord(contract.contractId().value(), key, at, new ObjectValue(fields), quality, change);
  }

  static OutputRecord error(EventRecord event, String sourceEventId, String reason) {
    return output(TemperatureContracts.ERROR, event.entityKey(), event.eventTime(),
        Map.of("deviceId", event.entityKey(), "sourceEventId", new TextValue(sourceEventId), "reason", new TextValue(reason)),
        BAD, new RecordChange.Append());
  }

  static String text(ObjectValue object, String field) {
    return ((TextValue) object.values().get(field)).value();
  }

  static long millis(TimestampValue timestamp) {
    if (timestamp.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("TEMPERATURE_TIME_NOT_MILLISECOND");
    return timestamp.instant().toEpochMilli();
  }

  static TimestampValue time(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }
}
