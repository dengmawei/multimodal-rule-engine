package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;

/** Read-only public configuration view; no normalization, I/O or runtime services. */
public record ConfigView(PublicValue.ObjectValue value) {
  public ConfigView {
    if (value == null) throw new IllegalArgumentException("configuration required");
  }

  public FieldValue field(String name) {
    return value.field(name);
  }
}
