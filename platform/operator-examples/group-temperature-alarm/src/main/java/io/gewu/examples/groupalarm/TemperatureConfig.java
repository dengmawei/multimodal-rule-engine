package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.Diagnostic;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import java.math.BigDecimal;

final class TemperatureConfig {
  static final String RELATION_ID = "relationId";
  static final String MAX_AGE = "maxAgeSeconds";
  static final String THRESHOLD = "thresholdCelsius";
  static final String SUSTAINED = "sustainedSeconds";
  static final int MAX_SECONDS = 86_400;
  private static final BigDecimal MAX_ABS_THRESHOLD = new BigDecimal("1000000000000");

  private TemperatureConfig() {}

  static Identity relationId(ConfigView config) {
    var setting = config.field(RELATION_ID);
    if (!setting.present()) return new Identity("rel-a");
    if (setting.value() instanceof TextValue text) return new Identity(text.value());
    throw new IllegalArgumentException("TEMPERATURE_RELATION_ID_INVALID");
  }

  static long durationMillis(ConfigView config, String field, int defaultSeconds) {
    BigDecimal value = number(config, field, BigDecimal.valueOf(defaultSeconds));
    long seconds = value.longValueExact();
    if (seconds < 1 || seconds > MAX_SECONDS) throw new IllegalArgumentException("TEMPERATURE_DURATION_OUT_OF_RANGE");
    return Math.multiplyExact(seconds, 1_000);
  }

  static BigDecimal threshold(ConfigView config) {
    BigDecimal threshold = number(config, THRESHOLD, BigDecimal.valueOf(85)).setScale(2);
    if (threshold.abs().compareTo(MAX_ABS_THRESHOLD) > 0) {
      throw new IllegalArgumentException("TEMPERATURE_THRESHOLD_OUT_OF_RANGE");
    }
    return threshold;
  }

  private static BigDecimal number(ConfigView config, String field, BigDecimal defaultValue) {
    var setting = config.field(field);
    if (!setting.present()) return defaultValue;
    if (setting.value() instanceof DecimalValue decimal) return decimal.value();
    throw new IllegalArgumentException("TEMPERATURE_NUMBER_REQUIRED");
  }

  static Diagnostic error(String field, String message) {
    return new Diagnostic("INVALID_TEMPERATURE_CONFIG", Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, "/" + field, null), message, null, false, null);
  }
}
