package io.gewu.platform.sdk;

/** Shared stateless entry. T04 constructs it but does not execute either design-time operation. */
public interface OperatorPlanner {
  ValidationResult validateConfig(ConfigView normalizedConfig);

  ResolvedNode resolve(ResolveContext context, ConfigView normalizedConfig, InputContracts inputs);
}
