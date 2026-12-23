package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import java.time.Instant;

/** 关联只拥有当前键各角色的最近读数。状态写入、等待、输出和定时意图由宿主整轮提交。 */
@SamplingEntry(packageId = "same-asset", packageVersion = "2.0.0", operatorType = "asset.associate")
public class SameAsset extends FieldPlan {
  private static final Identity TIMER = new Identity("asset-period");
  private static final TextValue DUE = new TextValue("$due");
  private static final ValueType READING = new ValueType.ObjectType(Map.of(
      "value", new ValueType.FieldSpec(new ValueType.NullableType(FLOAT64), true),
      "at", new ValueType.FieldSpec(TIMESTAMP, true)));
  record Role(String id, String field, String point, long age) {}
  private record Settings(Map<String, Role> roles, String trigger, long period) {}

  boolean periodic() { return false; }

  private static long millis(ObjectValue row, String key) {
    var value = row.values().get(key);
    check(value instanceof DecimalValue n && n.value().signum() > 0 && n.value().scale() <= 0
        && n.value().compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0, "INVALID_DURATION/" + key);
    return ((DecimalValue) value).value().longValueExact();
  }

  private Settings settings(ConfigView config) {
    var data = config.value();
    var roles = new LinkedHashMap<String, Role>();
    for (var item : rows(data, "roles")) {
      String id = fieldId(item);
      var role = new Role(id, text(item, "field"), text(item, "point"), millis(item, "ageMs"));
      new Identity(role.point());
      check(roles.put(id, role) == null, "DUPLICATE_ROLE/" + id);
    }
    String mode = data.values().containsKey("trigger") ? text(data, "trigger") : "any";
    check(periodic() == mode.equals("periodic"), "TRIGGER_PACKAGE");
    check(mode.equals("any") || mode.equals("specified") || periodic(), "UNKNOWN_TRIGGER");
    String selected = mode.equals("specified") ? text(data, "triggerRole") : null;
    check(selected != null || !data.values().containsKey("triggerRole"), "UNEXPECTED_TRIGGER_ROLE");
    check(selected == null || roles.containsKey(selected), "UNKNOWN_TRIGGER_ROLE");
    return new Settings(roles, selected, periodic() ? millis(data, "periodMs") : 0);
  }

  @Override public PortShape describePorts(ConfigView config) {
    settings(config);
    var ports = new ArrayList<PortContract>();
    var output = new ArrayList<PortContract.FieldRequirement>();
    for (var item : rows(config.value(), "roles")) {
      var id = fieldId(item);
      var unit = text(item, "unit");
      var field = text(item, "field");
      var kind = text(item, "kind");
      var required = new ArrayList<PortContract.FieldRequirement>();
      required.add(number(field, unit, true));
      required.add(new PortContract.FieldRequirement("sampleGroup", STRING, false));
      if (kind.equals("ROW")) required.add(new PortContract.FieldRequirement("fieldTimes", TIMES, false));
      ports.add(port(id, true, kind, required));
      output.add(number(id, unit, false));
    }
    ports.add(row(output));
    return new PortShape(ports);
  }

  @Override ResolvedNode bind(ResolveContext context, ConfigView config, InputContracts inputs) {
    var settings = settings(config);
    for (var item : rows(config.value(), "roles")) requireEdge(inputs, fieldId(item), item);
    var state = new StateDescriptor(context.nodeId(), "latest", StateDescriptor.Kind.MAP, KEY, READING,
        STRING, null, new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(16_384, settings.roles().size() + (periodic() ? 1 : 0)));
    return plan(context, config, List.of(state), null, periodic(), Map.of());
  }

  @Override public Association create(ResolvedNode node, OperatorContext context) {
    return new Association(context, settings(node.canonicalConfig()), node.stateDescriptors().get(0));
  }

  public static final class Association implements SamplingGroupOperator, TimerAware {
    private final OperatorContext context;
    private final Settings settings;
    private final StateDescriptor descriptor;
    private StateAccess.MapState latest;

    Association(OperatorContext context, Settings settings, StateDescriptor descriptor) {
      this.context = context;
      this.settings = settings;
      this.descriptor = descriptor;
    }

    public void open() { latest = context.state().map(descriptor); }
    public void close() { latest = null; }

    private static ObjectValue reading(PublicValue value, TimestampValue at) {
      return new ObjectValue(Map.of("value", value, "at", at));
    }

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      requireGroup(context, group);
      var now = group.inputs().get(0).event().eventTime();
      // 只存最近值。已过计划边界时由宿主先结算定时动作，否则新值会覆盖该时刻的历史。
      if (settings.period() > 0 && latest.get(DUE).present())
        check(!now.instant().isAfter(time(latest.get(DUE)).instant()), "PERIOD_PENDING");
      var changed = new TreeSet<String>();
      var received = new HashSet<String>();
      for (var input : group.inputs()) {
        String id = input.inputPortId();
        Role role = settings.roles().get(id);
        check(role != null && received.add(id), "INVALID_ROLE/" + id);
        var event = input.event();
        var at = original(event, role.field());
        check(!at.instant().isAfter(now.instant()), "FUTURE_FIELD/" + id);
        var key = new TextValue(id);
        var previous = latest.get(key);
        if (previous.present() && time(previous).instant().isAfter(at.instant())) continue;

        var value = event.payload().field(role.field()).value();
        // 上游字段失效也保留时间边界，迟到的旧值不能让它重新有效。
        latest.put(key, reading(value, at));
        changed.add(id);
      }
      // 同一报文中声明已到的点若在交接中丢失，整轮失败，禁止拿上一报补位。
      for (var role : settings.roles().values()) {
        var point = new Identity(role.point());
        if (group.sampling().rule().requiredPoints().contains(point)
            && group.sampling().reports().stream().anyMatch(report -> report.points().contains(point)))
          check(received.contains(role.id()), "INCOMPLETE_HANDOFF/" + role.id());
      }

      if (settings.period() > 0) {
        if (!latest.get(DUE).present()) schedule(now);
      } else if (!changed.isEmpty() && (settings.trigger() == null || changed.contains(settings.trigger()))) {
        emit(now, group.groupId(), changed, output);
      } else {
        context.diagnose(diagnostic("NOT_TRIGGERED", "未命中指定角色或采样早于最近值", Diagnostic.Phase.CONTRACT));
      }
    }

    private static TimestampValue time(FieldValue state) {
      return (TimestampValue) ((ObjectValue) state.value()).values().get("at");
    }

    private void schedule(TimestampValue after) {
      long start = after.instant().toEpochMilli();
      long next = Math.addExact(start, settings.period() - Math.floorMod(start, settings.period()));
      Instant instant = Instant.ofEpochMilli(next);
      var due = new TimestampValue(instant.getEpochSecond(), instant.getNano());
      context.timers().register(TIMER, due, NullValue.INSTANCE);
      latest.put(DUE, reading(new Float64Value(0), due));
    }

    @Override public void onTimer(TimerEvent timer, OutputCollector output) {
      check(settings.period() > 0 && timer.timerName().equals(TIMER)
          && latest.get(DUE).present() && time(latest.get(DUE)).equals(timer.dueTime()), "UNEXPECTED_TIMER");
      latest.remove(DUE);
      var id = new Identity("period." + timer.dueTime().instant().toEpochMilli());
      if (emit(timer.dueTime(), id, Set.of(), output)) schedule(timer.dueTime());
    }

    /** 计划时刻只用于判定时效。原采样时间逐字段携带，无有效读数时停止空转，等新报重新注册。 */
    private boolean emit(TimestampValue now, Identity group, Set<String> changed, OutputCollector output) {
      var fields = new LinkedHashMap<String, PublicValue>();
      var times = new ArrayList<PublicValue>();
      for (Role role : settings.roles().values()) {
        var state = latest.get(new TextValue(role.id()));
        if (!state.present() || time(state).instant().isAfter(now.instant())
            || !now.instant().isBefore(time(state).instant().plusMillis(role.age()))) {
          context.diagnose(diagnostic(state.present() ? "STALE_FIELD" : "WAITING_FIELD", role.id(),
              Diagnostic.Phase.CONTRACT));
          return false;
        }
        var value = ((ObjectValue) state.value()).values().get("value");
        if (value instanceof NullValue) {
          context.diagnose(diagnostic("FIELD_UNAVAILABLE", role.id(), Diagnostic.Phase.CONTRACT));
          return false;
        }
        fields.put(role.id(), value);
        times.add(fieldTime(role.id(), time(state)));
      }
      fields.put("fieldTimes", new ListValue(times));
      fields.put("sampleGroup", new TextValue(group.value()));
      fields.put("changedRoles", new ListValue(changed.stream().<PublicValue>map(TextValue::new).toList()));
      fields.put("fieldErrors", new ListValue(List.of()));
      output.emit("row", new OutputRecord("ROW", context.current().businessKey(), now, new ObjectValue(fields),
          new Quality(Set.of("DERIVED"), null, List.of(group)), new RecordChange.Append()));
      return true;
    }
  }
}
