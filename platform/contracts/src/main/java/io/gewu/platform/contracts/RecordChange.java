package io.gewu.platform.contracts;

import java.util.Objects;

/** Wire-independent changes. Representability does not grant runtime support for a change mode. */
public sealed interface RecordChange
    permits RecordChange.Append,
        RecordChange.Upsert,
        RecordChange.Delete,
        RecordChange.Add,
        RecordChange.Retract {
  /**
   * Append has no update/retract identity; the transport event identity is assigned by the host.
   */
  record Append() implements RecordChange {}

  record Upsert(Identity resultKey, Revision revision) implements RecordChange {
    public Upsert {
      Objects.requireNonNull(resultKey);
      Objects.requireNonNull(revision);
    }
  }

  record Delete(Identity resultKey, Revision revision) implements RecordChange {
    public Delete {
      Objects.requireNonNull(resultKey);
      Objects.requireNonNull(revision);
    }
  }

  record Add(Identity changeId, Identity resultKey) implements RecordChange {
    public Add {
      Objects.requireNonNull(changeId);
      Objects.requireNonNull(resultKey);
    }
  }

  record Retract(Identity changeId, Identity targetChangeId, Identity resultKey)
      implements RecordChange {
    public Retract {
      Objects.requireNonNull(changeId);
      Objects.requireNonNull(targetChangeId);
      Objects.requireNonNull(resultKey);
      if (changeId.equals(targetChangeId))
        throw new IllegalArgumentException("retraction must reference an earlier contribution");
    }
  }
}
