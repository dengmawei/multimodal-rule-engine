package io.gewu.platform.contracts;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 识别包描述中的能力及责任阶段。识别声明本身不授予执行权。 */
public final class ManifestCapabilityRegistry {
  public static final String SAMPLING_GROUP_V1 = "SAMPLING_GROUP_V1";
  public static final String MANAGED_VALUE_STATE_V1 = "MANAGED_VALUE_STATE_V1";
  public static final String BOUNDED_MAP_STATE_V1 = "BOUNDED_MAP_STATE_V1";
  public static final String CONTINUOUS_POINT_INPUT_V1 = "CONTINUOUS_POINT_INPUT_V1";
  public static final String STAGE_EXCHANGE_TIME_V1 = "STAGE_EXCHANGE_TIME_V1";
  public static final String GRID_ALIGNMENT_TIME_V1 = "GRID_ALIGNMENT_TIME_V1";
  public static final String INTERVAL_COVERAGE_TIME_V1 = "INTERVAL_COVERAGE_TIME_V1";
  public static final String MODE_COVERAGE_TIME_V1 = "MODE_COVERAGE_TIME_V1";
  private static final Map<String, Diagnostic.Phase> STAGES = Map.ofEntries(
      Map.entry(SAMPLING_GROUP_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(MANAGED_VALUE_STATE_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(BOUNDED_MAP_STATE_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry("STRICT_ASYNC_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("PACKAGE_ASYNC_EXECUTOR_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("CUSTOM_CODEC_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("KEYED_STATE_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("WATERMARK_AWARE_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("EVENT_TIME_TIMER_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("NAMESPACED_VALUE_STATE_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("PORT_DISCOVERY_V1", Diagnostic.Phase.PLANNING),
      Map.entry("BUSINESS_COVERAGE_V1", Diagnostic.Phase.DEPLOYMENT),
      Map.entry("BOUNDED_FINALIZE_BEFORE_TERMINAL", Diagnostic.Phase.DEPLOYMENT),
      Map.entry(CONTINUOUS_POINT_INPUT_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(STAGE_EXCHANGE_TIME_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(GRID_ALIGNMENT_TIME_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(INTERVAL_COVERAGE_TIME_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry(MODE_COVERAGE_TIME_V1, Diagnostic.Phase.DEPLOYMENT),
      Map.entry("config.validate", Diagnostic.Phase.PAGE),
      Map.entry("catalog.read", Diagnostic.Phase.PAGE),
      Map.entry("sample.preview", Diagnostic.Phase.PAGE));

  private ManifestCapabilityRegistry() {}

  public static Map<String, Diagnostic.Phase> stages() { return STAGES; }

  public static Set<String> deploymentRequirements(Manifest manifest) {
    return manifest.requiredCapabilities().stream()
        .filter(capability -> STAGES.get(capability)==Diagnostic.Phase.DEPLOYMENT)
        .collect(Collectors.toUnmodifiableSet());
  }
}
