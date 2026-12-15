package io.gewu.platform.packages.admission;

/** Sanitized boundary error: never include credentials, JDBC URLs or SDK exception text. */
public final class AdmissionException extends RuntimeException {
  private final String code;
  private final int status;

  public AdmissionException(String code, int status) {
    super(code);
    this.code = code;
    this.status = status;
  }

  public String code() {
    return code;
  }

  public int status() {
    return status;
  }

  public static AdmissionException forbidden() {
    return new AdmissionException("FORBIDDEN", 403);
  }
}
