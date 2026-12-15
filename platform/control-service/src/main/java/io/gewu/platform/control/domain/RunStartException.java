package io.gewu.platform.control.domain;

/** 稳定的准入和操作错误。未知结果通过同一请求身份恢复。 */
public final class RunStartException extends RuntimeException {
  private final int status;

  public RunStartException(String code, int status) {
    super(code);
    this.status = status;
  }

  public String code() { return getMessage(); }
  public int status() { return status; }
}
