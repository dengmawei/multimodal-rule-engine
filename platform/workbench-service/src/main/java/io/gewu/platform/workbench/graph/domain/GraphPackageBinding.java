package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.*;
import java.util.List;

/** 规范化/解析准备阶段固定的精确绑定；不是名称查找，也不表示当前可执行。 */
public record GraphPackageBinding(String digest, String operatorType, long generation) {

  public GraphPackageBinding {
    new PackageDigest(digest);
    if (operatorType == null
        || operatorType.length() > 1024
        || !operatorType.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+")
        || generation < 0) {
      throw new IllegalArgumentException("invalid exact package binding");
    }
  }

  public String key() {
    return PreparedGraphSnapshot
        .digest(List.of(digest, operatorType, Long.toString(generation)))
        .value();
  }
}
