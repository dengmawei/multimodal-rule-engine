package io.gewu.platform.control.api;

import java.sql.SQLException;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 未知结果保留原查询义务，服务日志仅记录诊断所需的异常类别和源码位置。 */
final class UnknownControlResult {
  private static final Logger LOG = LoggerFactory.getLogger(UnknownControlResult.class);

  private UnknownControlResult() {}

  static void log(String code, Exception failure) {
    Throwable root = failure;
    for (int depth = 0; root.getCause() != null && depth < 12; depth++) {
      root = root.getCause();
    }
    var firstPlatformFrame = Arrays.stream(failure.getStackTrace())
        .filter(frame -> frame.getClassName().startsWith("io.gewu.platform."))
        .findFirst().orElse(null);
    // JDBC 错误消息可能含语句、参数或环境地址。诊断只保留标准 SQLState 和厂商错误号。
    if (root instanceof SQLException sql) {
      LOG.warn("{} cause={} sqlState={} vendorCode={} location={}", code, root.getClass().getSimpleName(),
          sql.getSQLState(), sql.getErrorCode(), firstPlatformFrame);
    } else {
      LOG.warn("{} cause={} location={}", code, root.getClass().getSimpleName(), firstPlatformFrame);
    }
  }
}
