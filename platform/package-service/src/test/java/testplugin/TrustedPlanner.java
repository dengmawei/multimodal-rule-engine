package testplugin;

import io.gewu.platform.sdk.*;

/** Reviewed T04 fixture. Business methods must never run during entry verification. */
public class TrustedPlanner implements OperatorPlanner {
  public TrustedPlanner() {}

  public ValidationResult validateConfig(ConfigView config) {
    throw new AssertionError("MUST_NOT_CALL");
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    throw new AssertionError("MUST_NOT_CALL");
  }
}
