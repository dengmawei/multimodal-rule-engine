package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.List;

/**
 * Handle lookup must match ResolvedNode declarations. Every data operation checks the active
 * callback.
 */
public interface StateAccess {
  ValueState value(StateDescriptor descriptor);

  MapState map(StateDescriptor descriptor);

  ListState list(StateDescriptor descriptor);

  interface ValueState {
    FieldValue read();

    void update(PublicValue value);

    void clear();

    ValueState inNamespace(PublicValue namespace);
  }

  interface MapState {
    FieldValue get(PublicValue key);

    void put(PublicValue key, PublicValue value);

    void remove(PublicValue key);

    void clear();

    /**
     * Offset/bounds validated by host; ordering fixed by the declared codec, never hash iteration.
     */
    List<Entry> read(long offset, int limit);

    MapState inNamespace(PublicValue namespace);
  }

  record Entry(PublicValue key, PublicValue value) {
    public Entry {
      java.util.Objects.requireNonNull(key);
      java.util.Objects.requireNonNull(value);
    }
  }

  interface ListState {
    void append(PublicValue value);

    List<PublicValue> read(long offset, int limit);

    void clear();

    ListState inNamespace(PublicValue namespace);
  }
}
