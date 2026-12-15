package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * Node demands, not scheduling instructions. Every profile must be admitted by the host separately.
 */
public record NodeRequirements(
    Partition partition,
    Time time,
    Identity orderingProfile,
    AsyncMode asyncMode,
    Set<EventContract.ChangeMode> outputChanges,
    Identity publicationProfile,
    Identity resourceClass) {
  public NodeRequirements {
    Objects.requireNonNull(partition);
    Objects.requireNonNull(time);
    Objects.requireNonNull(orderingProfile);
    Objects.requireNonNull(asyncMode);
    outputChanges = Set.copyOf(outputChanges);
    Objects.requireNonNull(publicationProfile);
    Objects.requireNonNull(resourceClass);
  }

  public enum AsyncMode {
    NONE,
    STRICT
  }

  /**
   * Both fields absent means unkeyed. A keyed declaration must provide both identity and encoding.
   */
  public record Partition(Identity keyDomain, EventContract.KeySemantics keySemantics) {
    public Partition {
      if ((keyDomain == null) != (keySemantics == null))
        throw new IllegalArgumentException("key domain and semantics must appear together");
    }
  }

  public record Time(
      EventContract.TimeDomain domain,
      Identity profile,
      boolean completeChangesRequired,
      boolean boundedEndRequired) {
    public static final Identity POINT_EVENT_TIME_MS_V1 = new Identity("point-event-time-ms-v1");
    public static final Identity STAGE_EXCHANGE_EVENT_TIME_MS_V1 = new Identity("stage-exchange-event-time-ms-v1");
    public static final Identity GRID_ALIGNMENT_EVENT_TIME_MS_V1 = new Identity("grid-alignment-event-time-ms-v1");
    public static final Identity INTERVAL_COVERAGE_EVENT_TIME_MS_V1 = new Identity("interval-coverage-event-time-ms-v1");
    public static final Identity MODE_COVERAGE_EVENT_TIME_MS_V1 = new Identity("mode-coverage-event-time-ms-v1");
    public static final int POINT_EVENT_TIME_QUANTUM_NANOS = 1_000_000;

    public Time {
      Objects.requireNonNull(domain);
      Objects.requireNonNull(profile);
      if (POINT_EVENT_TIME_MS_V1.equals(profile)
          && (domain != EventContract.TimeDomain.EVENT_TIME || completeChangesRequired)) {
        throw new IllegalArgumentException("点样本时间协议要求事件时间，且不能声明完整变化序列。");
      }
      if (usesMilliseconds(profile) && domain != EventContract.TimeDomain.EVENT_TIME) {
        throw new IllegalArgumentException("阶段时间交换要求声明事件时间。");
      }
    }

    public static boolean usesMilliseconds(Identity profile) {
      return POINT_EVENT_TIME_MS_V1.equals(profile) || STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(profile)
          || usesBoundedStageTime(profile);
    }

    public static boolean usesBoundedStageTime(Identity profile) {
      return GRID_ALIGNMENT_EVENT_TIME_MS_V1.equals(profile) || INTERVAL_COVERAGE_EVENT_TIME_MS_V1.equals(profile)
          || MODE_COVERAGE_EVENT_TIME_MS_V1.equals(profile);
    }
  }
}
