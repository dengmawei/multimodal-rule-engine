package io.gewu.platform.worker.commit;

/**
 * 仅记录一次同步采样接管在线程内的耗时。分区日志各自建写者、核权、回放，
 * 此处不保留许可、客户端或内容。子项与宿主耗时有包含关系，不能相加。
 */
public final class SamplingCost implements AutoCloseable {
  private static final ThreadLocal<SamplingCost> ACTIVE = new ThreadLocal<>();
  private long calls, callbackNanos, opens, replayNanos, fenceNanos, prefixNanos;

  private final java.util.Map<String, java.util.LongSummaryStatistics> callbacks = new java.util.TreeMap<>();

  private SamplingCost() {}

  public static SamplingCost begin() {
    if (ACTIVE.get() != null) throw new IllegalStateException("SAMPLING_COST_ALREADY_ACTIVE");
    var cost = new SamplingCost();
    ACTIVE.set(cost);
    return cost;
  }

  public static void callback(String operation, long nanos) {
    var cost = ACTIVE.get();
    if (cost != null) {
      cost.callbacks.computeIfAbsent(operation, ignored -> new java.util.LongSummaryStatistics()).accept(nanos);
      cost.calls++;
      cost.callbackNanos += nanos;
    }
  }

  static void replay(long total, long fence, long prefix) {
    var cost = ACTIVE.get();
    if (cost != null) {
      cost.opens++;
      cost.replayNanos += total;
      cost.fenceNanos += fence;
      cost.prefixNanos += prefix;
    }
  }

  /** 只按协议操作名汇总，不记录任何回调入参。 */
  public String breakdown() {
    var text = new StringBuilder();
    callbacks.forEach((name, stats) -> text.append(' ').append(name).append("Calls=").append(stats.getCount())
        .append(' ').append(name).append("Us=").append(stats.getSum() / 1000));
    return text.toString();
  }

  public long calls() { return calls; }
  public long callbackUs() { return callbackNanos / 1000; }
  public long opens() { return opens; }
  public long replayUs() { return replayNanos / 1000; }
  public long fenceUs() { return fenceNanos / 1000; }
  public long prefixUs() { return prefixNanos / 1000; }

  @Override public void close() { ACTIVE.remove(); }
}
