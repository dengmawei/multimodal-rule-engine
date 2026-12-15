package io.gewu.platform.contracts;

/** Missing is an absent object member, never a fabricated JSON null. */
public final class FieldValue {
  private final PublicValue value;

  private FieldValue(PublicValue value) {
    this.value = value;
  }

  public static FieldValue missing() {
    return new FieldValue(null);
  }

  public static FieldValue of(PublicValue value) {
    return new FieldValue(Checks.required(value, "value"));
  }

  public boolean present() {
    return value != null;
  }

  public PublicValue value() {
    if (!present()) throw new IllegalStateException("field is missing");
    return value;
  }
}
