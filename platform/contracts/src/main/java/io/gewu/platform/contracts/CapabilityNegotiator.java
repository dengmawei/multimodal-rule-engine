package io.gewu.platform.contracts;

import java.util.*;

/** Pure comparison of declarations for a caller-selected phase, not a permission grant. */
public final class CapabilityNegotiator {
  private CapabilityNegotiator() {}

  public enum Fallback {
    OMIT_FEATURE
  }

  public record Result(
      Set<String> missingRequired, Set<String> enabledOptional, Set<String> omittedOptional) {
    public Result {
      missingRequired = Set.copyOf(missingRequired);
      enabledOptional = Set.copyOf(enabledOptional);
      omittedOptional = Set.copyOf(omittedOptional);
    }

    public boolean accepted() {
      return missingRequired.isEmpty();
    }
  }

  public static Result negotiate(
      Set<String> required, Map<String, Fallback> optional, Set<String> supported) {
    required = Checks.capabilities(required);
    supported = Checks.capabilities(supported);
    Checks.required(optional, "optional");
    Set<String> missing = new HashSet<>(required);
    missing.removeAll(supported);
    Set<String> enabled = new HashSet<>(), omitted = new HashSet<>();
    for (var e : optional.entrySet()) {
      Checks.token(e.getKey(), "optional capability");
      Checks.required(e.getValue(), "fallback");
      if (required.contains(e.getKey()))
        throw new IllegalArgumentException("required/optional overlap");
      if (supported.contains(e.getKey())) enabled.add(e.getKey());
      else omitted.add(e.getKey());
    }
    return new Result(missing, enabled, omitted);
  }
}
