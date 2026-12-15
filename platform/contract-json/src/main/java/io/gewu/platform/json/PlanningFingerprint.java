package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 对已准入结构或公共类型做稳定散列。域分隔避免不同用途的相同文本共享证明。 */
public final class PlanningFingerprint {
  private PlanningFingerprint() {}

  public static PackageDigest of(String domain, Object value) {
    var encoded = JsonSupport.write(RecordWire.writeStable(List.of(new Identity(domain), value)));
    return PackageDigest.ofBytes(encoded.getBytes(StandardCharsets.UTF_8));
  }
}
