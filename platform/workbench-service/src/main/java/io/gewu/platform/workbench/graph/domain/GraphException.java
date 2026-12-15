package io.gewu.platform.workbench.graph.domain;

/** 业务拒绝使用稳定代码；数据库故障保留为结果未知，不伪装为 CAS 冲突。 */
public final class GraphException extends RuntimeException {

  private final String code;
  private final int status;

  public GraphException(String code, int status) {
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
}
