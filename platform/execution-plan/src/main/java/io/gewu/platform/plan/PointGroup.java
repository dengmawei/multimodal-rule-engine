package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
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

  public PointGroup(AssetBindingSnapshot snapshot, long validityMillis) {
    if (validityMillis <= 0 || snapshot.template().type() != ValueType.Primitive.FLOAT64)
      throw new IllegalArgumentException("均值要求正有效期和浮点测点");
    this.snapshot = snapshot;
    this.validityMillis = validityMillis;
  }

  public PointGroup copy() {
    var copy = new PointGroup(snapshot, validityMillis);
    copy.latest.putAll(latest);
    copy.lastTime = lastTime;
    copy.sequence = sequence;
    return copy;
  }

  /** 只在工作副本上替换本泵贡献。迟到的旧事件不能覆盖已观察到的更新。 */
  public Result evaluate(List<DataStreamContract.Reading> readings) {
    return associate(resolve(readings)).finish();
  }

  public BusinessReading resolve(List<Reading> readings) {
    return readings.stream().map(snapshot::resolve).flatMap(Optional::stream)
        .findFirst().orElseThrow();
  }

  /** 关联阶段只产生完整成员集合。缺员仍占关联序号，但不消费均值阶段的位置。 */
  public record Association(long sequence, BusinessReading reading, List<Identity> missing,
                     List<BusinessReading> members) {
    public Result finish() {
      return new Result(sequence, reading, missing, members,
          missing.isEmpty() ? OptionalDouble.of(average(members)) : OptionalDouble.empty());
    }
  }

  public Association associate(BusinessReading update) {
    replace(update);
    return current(update);
  }

  /** 已提交增量只替换贡献，不重新执行集合关联、均温或输出。 */
  public void replace(BusinessReading update) {
    long time = update.reading().timestampMillis();
    if (time < lastTime) throw new IllegalStateException("EVENT_TIME_REGRESSION");

    // 等待期间也保留新样本。以本次采样为时间基准，恰好到期时不能缩小分母。
    latest.put(update.assetId(), update);
    lastTime = time;
    sequence = Math.incrementExact(sequence);
  }

  /** 下游重开时从已接管的最近值读取原集合，不能再次覆盖成员或增加关联序号。 */
  public Association current(BusinessReading update) {
    long time = update.reading().timestampMillis();
    if (time != lastTime || !update.equals(latest.get(update.assetId())))
      throw new IllegalStateException("TRIGGER_MISMATCH");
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
    return new Association(sequence, update, List.copyOf(missing),
        missing.isEmpty() ? List.copyOf(members) : List.of());
  }

  /** 诊断只读本次关联后的贡献，包括已过期但尚未被覆盖的采样。 */
  public BusinessReading latest(Identity asset) {
    return latest.get(asset);
  }

  /** 本地恢复只保留每泵一个采样。流、测点和绑定从已核对摘要的同一计划还原。 */
  public record Sample(int partition, long position, Identity asset, long time, double value) {
    public static Sample of(BusinessReading member) {
      var reading = member.reading();
      return new Sample(reading.source().partition(), reading.source().position(), member.assetId(),
          reading.timestampMillis(), ((PublicValue.Float64Value) reading.value()).value());
    }
  }

  public record State(long sequence, List<Sample> latest) {
    public State { latest = List.copyOf(latest); }
  }

  public State state() {
    return new State(sequence, snapshot.members().stream().map(latest::get)
        .filter(Objects::nonNull).map(Sample::of).toList());
  }

  public BusinessReading restore(Sample sample) {
    var binding = snapshot.bindings().get(sample.asset());
    var field = snapshot.stream().fields().stream()
        .filter(f -> f.fieldPath().equals(binding.fieldPath())).findFirst().orElseThrow();
    var source = new RecordPosition(snapshot.stream().ref(), sample.partition(), sample.position());
    return snapshot.resolve(new Reading(source, binding.deviceId(), sample.time(), field,
        new PublicValue.Float64Value(sample.value()))).orElseThrow();
  }

  public PointGroup restore(State state) {
    var group = new PointGroup(snapshot, validityMillis);
    for (var sample : state.latest()) {
      group.latest.put(sample.asset(), restore(sample));
      group.lastTime = Math.max(group.lastTime, sample.time());
    }
    group.sequence = state.sequence();
    if (group.latest.size() != state.latest().size() || group.sequence < group.latest.size()
        || (group.sequence > 0 && group.latest.isEmpty()))
      throw new IllegalStateException("INVALID_GROUP_STATE");
    return group;
  }

  private static double average(List<BusinessReading> members) {
    // int 范围内的整数读数可精确合计到 long（成员数也受 int 限制）。
    // 任一小数或超范围读数仍走原十进制规则，除法精度和缺员语义不变。
    long integral = 0;
    BigDecimal sum = null;
    for (var member : members) {
      double value = ((PublicValue.Float64Value) member.reading().value()).value();
      if (sum == null && value == (int) value) {
        integral += (int) value;
      } else {
        if (sum == null) sum = BigDecimal.valueOf(integral);
        sum = sum.add(BigDecimal.valueOf(value));
      }
    }
    if (sum == null) sum = BigDecimal.valueOf(integral);
    return sum.divide(BigDecimal.valueOf(members.size()), MathContext.DECIMAL128).doubleValue();
  }
}
