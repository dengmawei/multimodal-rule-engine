package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

/** 一份机组快照对应一份最近值。分发器只让一个任务顺序更新本组工作副本。 */
public final class PointGroup {
  /** 组内序号从 1 开始，缺员也占一个序号。只有全员有效才返回完整成员及均值。 */
  public record Result(long sequence, BusinessReading reading, List<Identity> missing,
                       List<BusinessReading> members, OptionalDouble mean) {
    public Result {
      missing = List.copyOf(missing);
      members = List.copyOf(members);
    }
  }

  private final AssetBindingSnapshot snapshot;
  private final long validityMillis;
  private final Map<Identity, BusinessReading> latest = new HashMap<>();
  private long lastTime = Long.MIN_VALUE;
  private long sequence;

  PointGroup(AssetBindingSnapshot snapshot, long validityMillis) {
    if (validityMillis <= 0 || snapshot.template().type() != ValueType.Primitive.FLOAT64)
      throw new IllegalArgumentException("均值要求正有效期和浮点测点");
    this.snapshot = snapshot;
    this.validityMillis = validityMillis;
  }

  PointGroup copy() {
    var copy = new PointGroup(snapshot, validityMillis);
    copy.latest.putAll(latest);
    copy.lastTime = lastTime;
    copy.sequence = sequence;
    return copy;
  }

  /** 只在工作副本上替换本泵贡献。迟到的旧事件不能覆盖已观察到的更新。 */
  Result evaluate(List<DataStreamContract.Reading> readings) {
    var update = readings.stream().map(snapshot::resolve).flatMap(Optional::stream)
        .findFirst().orElseThrow();
    long time = update.reading().timestampMillis();
    if (time < lastTime) throw new IllegalStateException("EVENT_TIME_REGRESSION");

    // 等待期间也保留新样本。以本次采样为时间基准，恰好到期时不能缩小分母。
    latest.put(update.assetId(), update);
    lastTime = time;
    sequence = Math.incrementExact(sequence);
    var missing = new ArrayList<Identity>();
    var members = new ArrayList<BusinessReading>();
    for (var asset : snapshot.members()) {
      var member = latest.get(asset);
      if (member == null || Long.compareUnsigned(time - member.reading().timestampMillis(), validityMillis) >= 0) {
        missing.add(asset);
        continue;
      }
      members.add(member);
    }
    return missing.isEmpty()
        ? new Result(sequence, update, missing, members, OptionalDouble.of(average(members)))
        : new Result(sequence, update, missing, List.of(), OptionalDouble.empty());
  }

  private static double average(List<BusinessReading> members) {
    var sum = BigDecimal.ZERO;
    for (var member : members) {
      var value = (PublicValue.Float64Value) member.reading().value();
      sum = sum.add(BigDecimal.valueOf(value.value()));
    }
    return sum.divide(BigDecimal.valueOf(members.size()), MathContext.DECIMAL128).doubleValue();
  }
}
