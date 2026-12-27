package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static io.gewu.examples.power.PowerPlanner.*;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.EVENT_TIME;

/** 宿主按设备和原采样时间串行投递，先排空到期动作。状态、动作与终值随分区原批一起提交。 */
public final class PowerIntegral implements Operator, TimerAwareV2 {
  public static final class Factory implements OperatorFactory {
    @Override public PowerIntegral create(ResolvedNode node, OperatorContext context) {
      return new PowerIntegral(node, context);
    }
  }

  private static final Identity ADVANCE = new Identity("advance-integral");
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(6);
  private static final EventContract INPUT = input();
  private final OperatorContext context;
  private final Settings settings;
  private final StateAccess.ValueState state;

  private PowerIntegral(ResolvedNode node, OperatorContext context) {
    this.context = context;
    settings = Settings.read(node.canonicalConfig().value());
    state = context.state().value(node.stateDescriptors().get(0));
  }

  @Override public void open() {}
  @Override public void close() {}

  @Override public void onEvent(InputEvent input, OutputCollector out) {
    var event = input.event();
    var payload = event.payload();
    if (!"in".equals(input.inputPortId()) || !context.current().businessKey().equals(event.entityKey())
        || !INPUT.recordKinds().contains(event.recordKind()) || !(event.change() instanceof RecordChange.Append)
        || !INPUT.fields().keySet().equals(payload.values().keySet()))
      throw new IllegalArgumentException("POWER_BINDING_MISMATCH");
    if (!settings.field().equals(string(payload, "field"))
        || !((BooleanValue) payload.values().get("measured")).value()) return;

    long at = millis(event.eventTime());
    var watermark = context.current().watermark();
    if (watermark != null && at < millis(watermark)) {
      context.diagnose(new Diagnostic("SEALED_POWER", Diagnostic.Severity.INFO, Diagnostic.Phase.CONTRACT,
          new Diagnostic.Location(null, "", null), "已封闭读数不改写积分。", event.eventId().value(), false, null));
      return;
    }

    String sample = new Identity(string(payload, "sampleId")).value();
    var raw = payload.values().get("value");
    BigDecimal power = raw == NullValue.INSTANCE || !event.quality().flags().equals(Set.of("GOOD"))
        ? null : exact(((DecimalValue) raw).value());
    if (power != null && power.signum() < 0 && !"NET".equals(settings.direction()))
      throw new IllegalArgumentException("POWER_DIRECTION_MISMATCH");

    var saved = state.read();
    var window = saved.present() ? new Window((ObjectValue) saved.value()) : new Window(settings.start(at));
    if (saved.present()) {
      if (at < window.through || at >= window.end())
        throw new IllegalStateException("ORDERED_POWER_REQUIRED");
      if (at == window.sampleTime) {
        // 同刻冲突不能重放成有效功率。该时刻之前已计的面积仍有效。
        if (window.conflict || sample.equals(window.sampleId) && Objects.equals(power, window.power)) return;
        window.conflict = true;
        window.power = null;
        window.validUntil = at;
        window.save();
        return;
      }
      if (sample.equals(window.sampleId)) throw new IllegalArgumentException("SAMPLE_TIME_CHANGED");
    }

    window.integrate(at);
    window.sampleId = sample;
    window.sampleTime = at;
    window.power = power;
    window.validUntil = power == null ? at : Math.addExact(at, settings.ttl());
    window.conflict = false;
    window.save();
  }

  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector out) {
    var window = new Window((ObjectValue) state.read().value());
    long at = timer.action().dueMillis();
    if (!ADVANCE.equals(timer.action().slot()) || window.next() != at
        || !new Int64Value(window.start).equals(timer.payload()))
      throw new IllegalStateException("POWER_TIMER_MISMATCH");

    window.integrate(at);
    if (at == window.end()) {
      window.publish(out);
      // 只续开仍有有效依据的相邻窗口。没有依据时释放工作集，等待下一笔实测。
      if (at >= window.validUntil) {
        state.clear();
        return;
      }
      window.start = at;
      window.area = ZERO;
      window.covered = 0;
      window.reason = null;
    }
    window.save();
  }

  /** 仅在当前回调内可变。恢复时使用原截止和已计边界，不用回调时钟重建前值寿命。 */
  private final class Window {
    long start, through, covered, sampleTime, validUntil;
    String sampleId, reason;
    BigDecimal power, area = ZERO;
    boolean conflict;

    Window(long start) {
      this.start = through = start;
    }

    Window(ObjectValue saved) {
      start = integer(saved, "start");
      through = integer(saved, "through");
      covered = integer(saved, "covered");
      sampleTime = integer(saved, "sampleTime");
      validUntil = integer(saved, "validUntil");
      sampleId = string(saved, "sampleId");
      var values = saved.values();
      conflict = ((BooleanValue) values.get("conflict")).value();
      reason = values.get("reason") == NullValue.INSTANCE ? null : string(saved, "reason");
      power = values.get("power") == NullValue.INSTANCE ? null : ((DecimalValue) values.get("power")).value();
      area = ((DecimalValue) values.get("area")).value();
    }

    long end() { return Math.addExact(start, settings.period()); }

    long next() { return validUntil > through ? Math.min(validUntil, end()) : end(); }

    void integrate(long at) {
      // 上一笔仅贡献 [through, at) 与其有效期的交集。真实零仍计覆盖，缺口只记首因。
      long duration = power == null ? 0 : Math.max(0, Math.min(at, validUntil) - through);
      if (duration > 0) {
        area = area.add(power.multiply(BigDecimal.valueOf(duration)));
        covered += duration;
      }
      if (duration < at - through && reason == null) {
        if (sampleId == null) reason = "NO_BASELINE";
        else if (conflict) reason = "CONFLICT";
        else reason = power == null ? "BAD_SAMPLE" : "EXPIRED";
      }
      through = at;
    }

    void save() {
      state.update(new ObjectValue(Map.of(
          "start", new Int64Value(start), "through", new Int64Value(through),
          "covered", new Int64Value(covered), "area", new DecimalValue(area),
          "sampleId", text(sampleId), "sampleTime", new Int64Value(sampleTime),
          "power", decimal(power), "validUntil", new Int64Value(validUntil),
          "conflict", new BooleanValue(conflict), "reason", reason == null ? NullValue.INSTANCE : text(reason))));
      context.managedTime().register(ADVANCE, EVENT_TIME, next(), new Int64Value(start));
    }

    void publish(OutputCollector out) {
      // 只在终值换算时舍入一次。独立统计契约保留方向，净量不进入非负区间流。
      var confirmed = decimal(area.divide(BigDecimal.valueOf(3_600_000), NUMBER.scale(), RoundingMode.HALF_UP));
      long missing = settings.period() - covered;
      var fields = new HashMap<String, PublicValue>();
      fields.put("field", text(settings.field()));
      fields.put("direction", text(settings.direction()));
      fields.put("start", stamp(start));
      fields.put("end", stamp(end()));
      fields.put("sampleId", text(sampleId));
      fields.put("sampleTime", stamp(sampleTime));
      fields.put("validUntil", stamp(validUntil));
      fields.put("coveredMillis", new Int64Value(covered));
      fields.put("missingMillis", new Int64Value(missing));
      fields.put("reason", reason == null ? NullValue.INSTANCE : text(reason));
      fields.put("area", new DecimalValue(area));
      fields.put("confirmed", confirmed);
      fields.put("full", missing == 0 ? confirmed : NullValue.INSTANCE);
      out.emit("out", output(settings.kind(), context.current().businessKey(), end(), fields,
          missing == 0 ? "GOOD" : "UNKNOWN"));
    }
  }
}
