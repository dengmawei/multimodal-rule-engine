package io.gewu.platform.worker.host;

import io.gewu.platform.plan.SamplingValidity.*;
import java.util.*;

/** 仅管理及时分支贡献版本与截止，不改写算子状态。无效成员仍占用冻结分母。 */
final class MemberValidity {
  record Contribution(String member, long sampleMs, long offset, String payloadDigest, String commitDigest,
                      boolean available) {}
  record State(long throughMs, long expiries, Expiry lastExpiry, List<Contribution> active) {
    State { active = List.copyOf(active); }
    static State empty() { return new State(0, 0, null, List.of()); }
    Long due(long age) {
      return active.stream().map(c -> Math.addExact(c.sampleMs(), age)).min(Long::compare).orElse(null);
    }
  }

  /** 有输入时只结算严格早于原报的旧截止。同刻接替必须先消费同一已提交前缀内的全部报告。 */
  static State apply(Profile profile, State prior, long seq, long wake, boolean clock, Contribution input) {
    if (wake <= prior.throughMs() || clock && input != null) throw new IllegalStateException("VALIDITY_CLOCK_CONFLICT");
    if (input == null && !clock) return prior; // 原算子忽略迟到报告，只有入口前沿推进。
    if (input != null && (!profile.members().contains(input.member()) || input.sampleMs() > wake))
      throw new IllegalStateException("VALIDITY_SOURCE_CONFLICT");

    long through = clock ? wake - 1 : prior.throughMs();
    long cutoff = clock ? through : Math.max(through, input.sampleMs() - 1);
    // 迟到原件仍随本批登记。已被有效时钟封闭的贡献不能复活、清除新版本或向过去补失效。
    if (input != null && Math.addExact(input.sampleMs(), profile.age()) <= through) return prior;
    var next = new TreeMap<String, Contribution>();
    var due = prior.due(profile.age());
    var expiry = prior.lastExpiry();
    long count = prior.expiries();
    if (prior.active().size() == profile.members().size() && due != null && due <= cutoff) {
      expiry = new Expiry(seq, due, wake, "UNKNOWN");
      count = Math.incrementExact(count);
    }
    for (var row : prior.active()) {
      if (Math.addExact(row.sampleMs(), profile.age()) > cutoff) next.put(row.member(), row);
    }
    if (input != null) {
      var old = next.remove(input.member());
      if (old != null && (input.offset() <= old.offset() || input.sampleMs() < old.sampleMs()))
        throw new IllegalStateException("VALIDITY_VERSION_CONFLICT");
      if (input.available()) next.put(input.member(), input);
    }
    return new State(through, count, expiry, List.copyOf(next.values()));
  }

  private MemberValidity() {}
}
