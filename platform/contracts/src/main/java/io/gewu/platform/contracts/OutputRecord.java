package io.gewu.platform.contracts;

import java.util.Objects;

/** SDK section 8: business output intent, without host transport/commit/delivery identities. */
public record OutputRecord(
    String recordKind,
    PublicValue entityKey,
    PublicValue.TimestampValue eventTime,
    PublicValue.ObjectValue payload,
    Quality quality,
    RecordChange change) {
  public OutputRecord {
    Checks.token(recordKind, "recordKind");
    Objects.requireNonNull(entityKey);
    Objects.requireNonNull(eventTime);
    Objects.requireNonNull(payload);
    Objects.requireNonNull(quality);
    Objects.requireNonNull(change);
    if (!(entityKey instanceof PublicValue.TextValue
        || entityKey instanceof PublicValue.Int32Value
        || entityKey instanceof PublicValue.Int64Value
        || entityKey instanceof PublicValue.ObjectValue))
      throw new IllegalArgumentException(
          "entity key requires declared scalar or structured identity");
  }
}
