package io.gewu.platform.contracts;

/** 只携带稳定原因和相对当前契约的字段位置，避免在诊断中回显报文或整个绑定。 */
public final class PointContractException extends IllegalArgumentException {
  private final String pointer;
  private final String code;

  PointContractException(String pointer, String code) {
    super(code + " at " + pointer);
    this.pointer = pointer;
    this.code = code;
  }

  public String pointer() {
    return pointer;
  }

  public String code() {
    return code;
  }
}
