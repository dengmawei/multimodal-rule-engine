package io.gewu.platform.contracts;

import java.util.*;

/** Business event, not a watermark, acknowledgement, execution grant or commit message. */
public record EventRecord(Identity eventId, OutputRecord value, Map<String, Identity> trace) {
  public EventRecord {
    Objects.requireNonNull(eventId);
    Objects.requireNonNull(value);
    trace = Map.copyOf(Objects.requireNonNull(trace));
    if (trace.size() > 32) throw new IllegalArgumentException("bounded trace references required");
    trace.keySet().forEach(k -> Checks.token(k, "trace key"));
  }

  public String recordKind() {
    return value.recordKind();
  }

  public PublicValue entityKey() {
    return value.entityKey();
  }

  public PublicValue.TimestampValue eventTime() {
    return value.eventTime();
  }

  public PublicValue.ObjectValue payload() {
    return value.payload();
  }

  public Quality quality() {
    return value.quality();
  }

  public RecordChange change() {
    return value.change();
  }
}
