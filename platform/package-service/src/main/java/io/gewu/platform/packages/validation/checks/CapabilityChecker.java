package io.gewu.platform.packages.validation.checks;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.validation.ValidationFailure;
import io.gewu.platform.packages.validation.ValidationProfile;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.*;

/** Recognition is not runtime availability or permission. Stage ownership is fixed by host code. */
public final class CapabilityChecker {
  public static final Map<String, Diagnostic.Phase> STAGES = ManifestCapabilityRegistry.stages();

  public List<CheckResult> check(Manifest m, ValidationProfile profile) {
    long declarations =
        (long) m.requiredCapabilities().size()
            + m.providedCapabilities().size()
            + m.optionalCapabilities().size()
            + m.frontend().requestedCapabilities().size();
    if (declarations > profile.capabilityDeclarations())
      throw ValidationFailure.of(
          "CAPABILITY_LIMIT",
          "manifest.json",
          "Capability declaration count exceeds report budget");
    var out = new ArrayList<CheckResult>();
    // 回调入口与宿主调度是双向契约。可选能力不能替代任一方的必需声明。
    var required = m.requiredCapabilities();
    ManagedDeclarations.check(m);
    if (required.contains(SAMPLING_GROUP_V1) != m.providedCapabilities().contains(SAMPLING_GROUP_V1))
      throw ValidationFailure.at("SAMPLING_CAPABILITY_MISMATCH", "manifest.json", "/providedCapabilities",
          "采样组需要工厂提供回调，同时要求宿主支持整组调度");
    if ((required.contains(MANAGED_VALUE_STATE_V1) || required.contains(BOUNDED_MAP_STATE_V1))
        && !required.containsAll(Set.of(SAMPLING_GROUP_V1, "KEYED_STATE_V1")))
      throw ValidationFailure.at("SAMPLING_STATE_CAPABILITY_MISSING", "manifest.json", "/requiredCapabilities",
          "采样状态需要声明采样组与按键托管状态");
    var recognized =
        CapabilityNegotiator.negotiate(
            m.requiredCapabilities(), m.optionalCapabilities(), STAGES.keySet());
    if (!recognized.accepted())
      throw ValidationFailure.at(
          "UNKNOWN_REQUIRED_CAPABILITY",
          "manifest.json",
          "/requiredCapabilities",
          "Required capability is not in the host registry");
    deferred(
        out,
        "required",
        m.requiredCapabilities(),
        "Host capability must be checked at its owning stage");
    deferred(
        out,
        "provided",
        m.providedCapabilities(),
        "Package claim only; implementation has not been verified");
    for (String cap : new TreeSet<>(m.frontend().requestedCapabilities())) {
      if (!STAGES.containsKey(cap) || STAGES.get(cap) != Diagnostic.Phase.PAGE)
        throw ValidationFailure.at(
            "UNKNOWN_REQUESTED_CAPABILITY",
            "manifest.json",
            "/frontend/requestedCapabilities",
            "Page capability is not in the page registry");
    }
    deferred(
        out,
        "requested",
        m.frontend().requestedCapabilities(),
        "Page request is not a permission grant");
    // No optional runtime/page capability is enabled by the static checker.
    for (String cap : new TreeSet<>(m.optionalCapabilities().keySet()))
      out.add(
          new CheckResult(
              "capability.optional." + out.size(),
              CheckStatus.PASS,
              List.of(
                  diagnostic(
                      "OPTIONAL_OMITTED",
                      "/optionalCapabilities",
                      cap + ": OMIT_FEATURE; no capability enabled by static validation"))));
    return out;
  }

  private void deferred(List<CheckResult> out, String role, Set<String> caps, String message) {
    for (String cap : new TreeSet<>(caps))
      out.add(
          new CheckResult(
              "capability." + role + "." + out.size(),
              CheckStatus.NOT_VERIFIED,
              List.of(
                  diagnostic(
                      "CAPABILITY_DEFERRED",
                      "/"
                          + (role.equals("requested")
                              ? "frontend/requestedCapabilities"
                              : role + "Capabilities"),
                      cap
                          + ": "
                          + message
                          + (STAGES.containsKey(cap)
                              ? " (" + STAGES.get(cap) + ")"
                              : ManagedDeclarations.recognized().contains(cap)
                                  ? " (managed callback pending resolution)"
                                  : " (unknown provided claim; cannot enable)")))));
  }

  private Diagnostic diagnostic(String code, String pointer, String message) {
    return new Diagnostic(
        code,
        Diagnostic.Severity.INFO,
        Diagnostic.Phase.STATIC_INSTALL,
        new Diagnostic.Location(new PackagePath("manifest.json"), pointer, null),
        message,
        null,
        false,
        null);
  }
}
