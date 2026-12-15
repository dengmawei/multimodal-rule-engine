package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.Revision;
import java.math.BigInteger;

/** 修订沿用公共十进制字符串，既不受 JS 精度影响，也不截断为数据库 BIGINT。 */
public final class GraphRevisions {

  private GraphRevisions() {}

  public static Revision next(Revision revision) {
    return new Revision(new BigInteger(revision.value()).add(BigInteger.ONE).toString());
  }
}
