package io.gewu.platform.plan;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.sdk.NodeRequirements;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 已识别的内部时间语义。识别时间协议不代表执行端已支持。 */
public enum TimeProfile {
  POINT_EVENT_TIME_MS_V1,
  STAGE_EXCHANGE_EVENT_TIME_MS_V1,
  GRID_ALIGNMENT_EVENT_TIME_MS_V1,
  INTERVAL_COVERAGE_EVENT_TIME_MS_V1,
  MODE_COVERAGE_EVENT_TIME_MS_V1;

  private static final long WINDOW_SECONDS = 60;
  private static final int MILLIS_NANOS = NodeRequirements.Time.POINT_EVENT_TIME_QUANTUM_NANOS;
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();

  public static TimeProfile require(Identity id) {
    if (NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(id)) return POINT_EVENT_TIME_MS_V1;
    if (NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(id)) return STAGE_EXCHANGE_EVENT_TIME_MS_V1;
    if (NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1.equals(id)) return GRID_ALIGNMENT_EVENT_TIME_MS_V1;
    if (NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1.equals(id)) return INTERVAL_COVERAGE_EVENT_TIME_MS_V1;
    if (NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1.equals(id)) return MODE_COVERAGE_EVENT_TIME_MS_V1;
    throw new IllegalArgumentException("TIME_PROFILE_UNSUPPORTED");
  }

  public void requirePrecision(TimestampValue value) {
    if (value == null || value.nanoAdjustment() % MILLIS_NANOS != 0) {
      throw new IllegalArgumentException("EVENT_TIME_MILLISECOND_PRECISION_REQUIRED");
    }
  }

  public boolean accepts(EventContract contract) {
    var time = contract.timeSemantics();
    if (time.domain() != EventContract.TimeDomain.EVENT_TIME || !"eventTime".equals(time.field())
        || time.quantumNanos() % MILLIS_NANOS != 0
        || (this != POINT_EVENT_TIME_MS_V1 && time.quantumNanos() != MILLIS_NANOS)) return false;
    // 分支字段和覆盖前沿按同一端口冻结。旧宿主没有这些校验能力，不能接收联合事件。
    if (contract.recordKindFields() != null) {
      return (this == INTERVAL_COVERAGE_EVENT_TIME_MS_V1 && IntervalCoverageContract.matches(contract))
          || (this == MODE_COVERAGE_EVENT_TIME_MS_V1 && IntervalCoverageContract.matchesMode(contract));
    }
    var changes = contract.changeSemantics();
    if (changes.modes().equals(Set.of(EventContract.ChangeMode.APPEND))) return true;
    var effective = contract.fields().get("effectiveTime");
    if (this == INTERVAL_COVERAGE_EVENT_TIME_MS_V1 || this == MODE_COVERAGE_EVENT_TIME_MS_V1) {
      // 工况完整修订沿设备业务键传递。区间和 coverage 则继续使用联合 APPEND。
      return changes.modes().equals(Set.of(EventContract.ChangeMode.UPSERT))
          && changes.completeChanges() && !changes.deletesAllowed()
          && changes.resultKeyFields().equals(List.of("entityKey"))
          && "device".equals(contract.keySemantics().kind())
          && contract.keySemantics().fields().equals(List.of("entityKey"))
          && effective != null && effective.required() && effective.type() == ValueType.Primitive.TIMESTAMP;
    }
    var group = contract.fields().get("groupId");
    return this == STAGE_EXCHANGE_EVENT_TIME_MS_V1
        && changes.modes().equals(Set.of(EventContract.ChangeMode.UPSERT))
        && changes.completeChanges() && !changes.deletesAllowed()
        && changes.resultKeyFields().equals(List.of("groupId"))
        && "group".equals(contract.keySemantics().kind())
        && group != null && group.required() && group.type() == ValueType.Primitive.STRING
        && effective != null && effective.required() && effective.type() == ValueType.Primitive.TIMESTAMP;
  }

  /** 校验时间轮次的原业务记录。字段、质量和键仍在已绑定的端口契约处验证。 */
  void requireAppendEvent(String payload) {
    ExecutionRound.requireSize(payload);
    var event = EVENTS.decode(payload);
    requirePrecision(event.eventTime());
    if (!EVENTS.encode(event).equals(payload)) {
      throw new IllegalArgumentException("TIME_EVENT_PAYLOAD_NOT_CANONICAL");
    }
  }

  public boolean isLate(TimestampValue eventTime, TimestampValue publishedWatermark) {
    requirePrecision(eventTime);
    if (publishedWatermark == null) {
      return false;
    }
    requirePrecision(publishedWatermark);
    return eventTime.instant().isBefore(publishedWatermark.instant());
  }

  public boolean closes(Window window, TimestampValue watermark) {
    requirePrecision(watermark);
    return !watermark.instant().isBefore(window.end().instant());
  }

  /** 水位线仍按来源推进。有界窗口的名义到期只排空至分析终点。 */
  public TimestampValue timerBoundary(TimestampValue target, TimestampValue analysisEnd) {
    return analysisEnd != null && target.instant().isAfter(analysisEnd.instant()) ? analysisEnd : target;
  }

  public Window windowAt(TimestampValue eventTime, TimestampValue origin) {
    requirePrecision(eventTime);
    requirePrecision(origin);
    long seconds = eventTime.epochSeconds() - origin.epochSeconds();
    if (eventTime.nanoAdjustment() < origin.nanoAdjustment()) {
      seconds--;
    }
    long steps = Math.floorDiv(seconds, WINDOW_SECONDS);
    try {
      Instant start = origin.instant().plusSeconds(steps * WINDOW_SECONDS);
      return new Window(timestamp(start), timestamp(start.plusSeconds(WINDOW_SECONDS)));
    } catch (DateTimeException outOfRange) {
      throw new IllegalArgumentException("WINDOW_BOUNDARY_OUT_OF_RANGE", outOfRange);
    }
  }

  public TimestampValue finalPublication(
      TimestampValue analysisEnd, TimestampValue publishedWatermark, TimestampValue lastAcceptedTime) {
    requirePrecision(analysisEnd);
    Instant publication = analysisEnd.instant();
    if (publishedWatermark != null) {
      requirePrecision(publishedWatermark);
      try {
        Instant successor = publishedWatermark.instant().plusMillis(1);
        if (successor.isAfter(publication)) {
          publication = successor;
        }
      } catch (DateTimeException outOfRange) {
        throw new IllegalArgumentException("FINAL_PUBLICATION_TIME_OVERFLOW", outOfRange);
      }
    }
    if (lastAcceptedTime != null) {
      requirePrecision(lastAcceptedTime);
      if (lastAcceptedTime.instant().isAfter(publication)) {
        publication = lastAcceptedTime.instant();
      }
    }
    try {
      // 该有限 profile 的可靠入口与观察前沿采用有符号毫秒编码。
      publication.toEpochMilli();
    } catch (ArithmeticException outOfRange) {
      throw new IllegalArgumentException("FINAL_PUBLICATION_TIME_OVERFLOW", outOfRange);
    }
    return timestamp(publication);
  }

  private static TimestampValue timestamp(Instant instant) {
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  public record Window(TimestampValue start, TimestampValue end) {
    public Window {
      var profile = POINT_EVENT_TIME_MS_V1;
      profile.requirePrecision(start);
      profile.requirePrecision(end);
      // 名义窗固定 60 秒。EOF 的实际覆盖范围由 H 描述，不缩短名义窗口。
      if (end.epochSeconds() - start.epochSeconds() != WINDOW_SECONDS
          || end.nanoAdjustment() != start.nanoAdjustment()) {
        throw new IllegalArgumentException("WINDOW_BOUNDARY_INVALID");
      }
    }
  }
}
