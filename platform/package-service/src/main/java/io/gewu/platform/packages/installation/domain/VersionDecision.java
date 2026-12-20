package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.Manifest;
import java.util.Map;

/** 四个受审核的类型和包 ID 双向保留，避免换类型或换包名绕过审核。 */
public record VersionDecision(String actorId, String serviceActor, String requestId, String operatorType,
    String digest, long catalogGeneration, String validationAttemptId, Action action, String reason) {
  public enum Action { LIST, RECOMMEND, RESTRICT }
  public enum Selection { PENDING_REVIEW, LISTED, RECOMMENDED, RESTRICTED }

  private static final Map<String,String> PACKAGES = Map.of(
      "gewu.point.input", "point-input", "gewu.member.association", "member-association",
      "gewu.set.mean", "set-mean", "gewu.result.output", "result-output");

  public static boolean managed(Manifest manifest) {
    return PACKAGES.containsKey(manifest.operatorType()) || PACKAGES.containsValue(manifest.packageId());
  }

  public static boolean matches(Manifest manifest) {
    return manifest.packageId().equals(PACKAGES.get(manifest.operatorType()));
  }
}
