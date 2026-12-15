package io.gewu.examples.metershift;

import java.math.BigDecimal;

/** 相邻表计基线只提供一个可解释区间，复位、坏值与未经证明的回绕均保留未知责任。 */
final class MeterCalculation {
  private MeterCalculation() {}

  record Reading(long at, BigDecimal value, String generation, Integer rollovers, String invalidReason) {}

  record Delta(BigDecimal quantity, String reason) {
    static Delta unknown(String reason) {
      return new Delta(null, reason);
    }
  }

  static Delta between(Reading previous, Reading current, BigDecimal modulus, long maximumGap) {
    if (current.at() <= previous.at()) {
      throw new IllegalArgumentException("METER_PAIR_ORDER_INVALID");
    }
    if (current.invalidReason() != null || previous.invalidReason() != null) {
      return Delta.unknown(current.invalidReason() != null ? current.invalidReason() : previous.invalidReason());
    }
    if (!previous.generation().equals(current.generation())) {
      return Delta.unknown("RESET_MISSING_OLD_ENDPOINT");
    }
    if (Math.subtractExact(current.at(), previous.at()) > maximumGap) {
      return Delta.unknown("COUNTER_GAP_EXCEEDS_LIMIT");
    }

    int count = current.rollovers() == null ? -1 : current.rollovers();
    BigDecimal difference = current.value().subtract(previous.value());
    if (count == 0 && difference.signum() >= 0) {
      return new Delta(difference, null);
    }
    if (count == 1) {
      return new Delta(modulus.add(difference), null);
    }
    return Delta.unknown(count > 1 ? "UNSUPPORTED_MULTIPLE_WRAPS" : "AMBIGUOUS_WRAP");
  }
}
