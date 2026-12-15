package io.gewu.platform.workbench.preview.domain;

/** Sanitized local protocol failure, never an upstream body or credential. */
public final class PreviewException extends RuntimeException {
  private final String code;
  private final int status;
  public PreviewException(String code, int status) { super(code); this.code=code; this.status=status; }
  public String code() { return code; }
  public int status() { return status; }
}
