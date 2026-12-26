package io.gewu.platform.contracts;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 一个冻结分支的窗口截面。截止与进度标记在同一分支内按可靠序列排序。
 * 标记只封闭输入，定稿还需宿主排空前置动作并核验业务覆盖。
 */
public record RuntimeWindow(
    int formatVersion, Identity branchId, long startMillis, long endMillis,
    Policy policy, ProgressSource progressSource, Marker marker, Long finalizedAtMillis)
    implements RuntimeMessage {

  public enum Policy { TIMELY, STRICT }
  public enum ProgressSource { NONE, VERIFIED_MARKER, BOUNDED_DISORDER }
  public enum TimeSource { SAMPLE, FIRST_RECEIPT }
  public enum Domain { EVENT_TIME, RUNTIME_CLOCK }

  /** 同刻先结算旧区间，再失效和接替，最后取瞬时快照。 */
  public enum Phase { CLOSE_INTERVAL, EXPIRE, UPDATE, SNAPSHOT }

  public record Order(long timeMillis, Phase phase, long sourceOrder, long takeoverSeq, int subItem)
      implements Comparable<Order> {
    private static final Comparator<Order> ORDER = Comparator.comparingLong(Order::timeMillis)
        .thenComparing(Order::phase).thenComparingLong(Order::sourceOrder)
        .thenComparingLong(Order::takeoverSeq).thenComparingInt(Order::subItem);

    public Order {
      Checks.required(phase, "phase");
      if (sourceOrder < 0 || takeoverSeq < 1 || subItem < 0)
        throw new IllegalArgumentException("INVALID_ACTION_ORDER");
    }

    @Override public int compareTo(Order other) { return ORDER.compare(this, other); }
  }

  /** 一次分支接管的原报引用。首次接收替代采样时间仅适用于明确声明的无时间来源。 */
  public record Reading(
      int formatVersion, Identity branchId, SamplingEvent.Report report, TimeSource timeSource,
      long firstReceivedAtMillis, long takenAtMillis, long takeoverSeq,
      long sourceOrder, int subItem, long validForMillis) implements RuntimeMessage {
    public Reading {
      RuntimeMessage.requireVersion(formatVersion);
      List.of(branchId, report, timeSource);
      if (firstReceivedAtMillis > takenAtMillis || takeoverSeq < 1 || sourceOrder < 0 || subItem < 0
          || validForMillis <= 0 || report.timestampMillis() > Long.MAX_VALUE - validForMillis
          || timeSource == TimeSource.FIRST_RECEIPT && report.timestampMillis() != firstReceivedAtMillis)
        throw new IllegalArgumentException("INVALID_READING_TIME");
    }

    public Order order() {
      return new Order(report.timestampMillis(), Phase.UPDATE, sourceOrder, takeoverSeq, subItem);
    }

    public long expiresAtMillis() { return report.timestampMillis() + validForMillis; }

    public boolean validAt(long timeMillis) {
      return report.timestampMillis() <= timeMillis && timeMillis < expiresAtMillis();
    }

    /** 来源重读沿用原报与首次接收。分支接管位置由各分支独立持有。 */
    public void requireSameSource(Reading replay) {
      if (!report.equals(replay.report) || firstReceivedAtMillis != replay.firstReceivedAtMillis
          || timeSource != replay.timeSource || sourceOrder != replay.sourceOrder || subItem != replay.subItem)
        throw new IllegalArgumentException("SOURCE_REPLAY_CONFLICT");
    }
  }

  /** 及时分支给计划截止，严格分支给已核实的联合事件进度 W。两者都保留实际入队时刻。 */
  public record Marker(long takeoverSeq, long recordedAtMillis, Long cutoffMillis, Long progressMillis) {
    public Marker {
      if (takeoverSeq < 1 || (cutoffMillis == null) == (progressMillis == null)
          || cutoffMillis != null && cutoffMillis > recordedAtMillis)
        throw new IllegalArgumentException("INVALID_BRANCH_MARKER");
    }

    public boolean sealsInstant(long millis) { return progressMillis != null && millis < progressMillis; }
  }

  public RuntimeWindow {
    RuntimeMessage.requireVersion(formatVersion);
    List.of(branchId, policy, progressSource);
    if (startMillis >= endMillis) throw new IllegalArgumentException("INVALID_WINDOW");
    if (policy == Policy.STRICT && progressSource == ProgressSource.NONE)
      throw new IllegalArgumentException("TRUSTED_PROGRESS_REQUIRED");

    if (marker != null && ((policy == Policy.TIMELY) != (marker.cutoffMillis != null)
        || marker.cutoffMillis != null && marker.cutoffMillis < endMillis))
      throw new IllegalArgumentException("MARKER_POLICY_MISMATCH");
    if (finalizedAtMillis != null && (marker == null || finalizedAtMillis < marker.recordedAtMillis
        || marker.progressMillis != null && marker.progressMillis < endMillis))
      throw new IllegalArgumentException("PREMATURE_FINALIZATION");
  }

  public boolean contains(long eventMillis) { return startMillis <= eventMillis && eventMillis < endMillis; }

  public boolean inputClosed() {
    return marker != null && (policy == Policy.TIMELY || marker.progressMillis >= endMillis);
  }

  /** 按原可靠序列逐项判定。重放标记之前的历史时只传入此前已接纳的记录。 */
  public boolean accepts(Reading reading) {
    if (!branchId.equals(reading.branchId)) throw new IllegalArgumentException("WRONG_BRANCH");
    if (marker != null && marker.takeoverSeq == reading.takeoverSeq)
      throw new IllegalArgumentException("TAKEOVER_SEQUENCE_CONFLICT");

    long time = reading.report.timestampMillis();
    return contains(time) && (marker == null || reading.takeoverSeq < marker.takeoverSeq
        || policy == Policy.STRICT && !marker.sealsInstant(time));
  }

  /** 原截止或首次到窗尾的进度已固定参与集合。恢复只能补定稿，不能换一个更晚的截面。 */
  public void requireSuccessor(RuntimeWindow next) {
    if (!branchId.equals(next.branchId) || policy != next.policy || progressSource != next.progressSource
        || startMillis != next.startMillis || endMillis != next.endMillis)
      throw new IllegalArgumentException("WINDOW_MISMATCH");
    if (finalizedAtMillis != null && !equals(next))
      throw new IllegalArgumentException("WINDOW_ALREADY_FINAL");
    if (marker == null || Objects.equals(marker, next.marker)) return;

    if (inputClosed() || next.marker == null || next.marker.takeoverSeq <= marker.takeoverSeq
        || next.marker.progressMillis < marker.progressMillis)
      throw new IllegalArgumentException("INVALID_MARKER_ADVANCE");
  }
}
