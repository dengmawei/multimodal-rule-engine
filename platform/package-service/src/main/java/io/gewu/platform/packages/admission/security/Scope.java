package io.gewu.platform.packages.admission.security;

import io.gewu.platform.contracts.*;
import java.nio.charset.StandardCharsets;

/** One organization = one space; length-prefixed tuple cannot alias another tenant/org. */
public record Scope(String tenantId, String orgId) {
  public Scope {
    new Identity(tenantId);
    new Identity(orgId);
  }

  public String spaceId() {
    String tuple = tenantId.length() + ":" + tenantId + orgId.length() + ":" + orgId;
    return "space-"
        + PackageDigest.ofBytes(tuple.getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }
}
