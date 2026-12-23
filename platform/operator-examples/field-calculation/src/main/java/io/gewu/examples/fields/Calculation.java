package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import java.math.BigDecimal;

/** 各公式只读同一个输入视图。输出使用新对象，运行期业务错误仅使相应字段不可用。 */
@SamplingEntry(packageId = "field-arithmetic", packageVersion = "2.0.0", operatorType = "field.arithmetic")
public final class Calculation extends FieldPlan {
  private record Formula(String id, Expression expression, boolean percent) {
    String unit() { return percent ? "%" : expression.root.unit(); }

    BigDecimal evaluate(Map<String, BigDecimal> values) {
      var result = expression.root.value().evaluate(values);
      return percent && result != null ? result.movePointRight(2) : result;
    }
  }

  private record Spec(Map<String, String> inputs, Map<String, String> attributes, Set<String> positive,
      List<Formula> formulas, Set<String> retained) {
    static Spec parse(ConfigView config) {
      var data = config.value();
      var inputs = fields(data, "inputs");
      var attrs = data.values().containsKey("attributes") ? fields(data, "attributes") : Map.<String, String>of();
      var units = new HashMap<>(inputs);
      attrs.forEach((id, unit) -> units.put("$" + id, unit));
      var formulas = new ArrayList<Formula>();
      var ids = new HashSet<>(inputs.keySet());
      var used = new HashSet<String>();
      for (var row : rows(data, "formulas")) {
        String id = fieldId(row);
        check(ids.add(id), "DUPLICATE_FIELD/" + id);
        try {
          var expression = new Expression(text(row, "expression"), units);
          boolean percent = new BooleanValue(true).equals(row.values().get("percent"));
          check(!percent || expression.root.unit().equals("1"), "PERCENT_REQUIRES_RATIO");
          var formula = new Formula(id, expression, percent);
          formula.evaluate(Map.of());
          formulas.add(formula);
          used.addAll(expression.references());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
          throw new IllegalArgumentException("FORMULA/" + id + "/" + invalid.getMessage());
        }
      }

      var selected = new LinkedHashSet<String>();
      switch (data.values().containsKey("retain") ? text(data, "retain") : "all") {
        case "all" -> selected.addAll(inputs.keySet());
        case "results" -> { }
        case "selected" -> {
          check(data.values().get("selected") instanceof ListValue, "SELECTION_REQUIRED");
          for (var value : ((ListValue) data.values().get("selected")).values()) {
            check(value instanceof TextValue s && inputs.containsKey(s.value()) && selected.add(s.value()),
                "INVALID_SELECTION");
          }
          check(!selected.isEmpty(), "SELECTION_REQUIRED");
        }
        default -> throw new IllegalArgumentException("RETENTION_MODE");
      }
      var required = new TreeMap<String, String>();
      attrs.forEach((key, unit) -> { if (used.contains("$" + key)) required.put(key, unit); });
      if (!required.isEmpty()) new Identity(text(data, "snapshot"));
      var positive = new TreeSet<String>();
      if (!required.isEmpty()) {
        for (var attr : rows(data, "attributes"))
          if (new BooleanValue(true).equals(attr.values().get("positive"))) positive.add(fieldId(attr));
      }
      return new Spec(inputs, required, positive, formulas, selected);
    }

    /** 在解析或打开精确包时一次性读取，禁止逐事件回查目录。 */
    Map<String, Map<String, BigDecimal>> freeze(ResourceSnapshot snapshot) {
      if (attributes.isEmpty()) return Map.of();
      var result = new HashMap<String, Map<String, BigDecimal>>();
      for (var asset : snapshot.description().values().keySet()) {
        var values = new HashMap<String, BigDecimal>();
        attributes.forEach((name, unit) -> {
          var item = FrozenAssets.lookup(snapshot, asset, "attributes", name);
          var value = item.values().get("value");
          check(text(item, "unit").equals(unit), "ATTRIBUTE_UNIT/" + asset + "/" + name);
          BigDecimal number;
          if (value instanceof Float64Value f) number = BigDecimal.valueOf(f.value());
          else if (value instanceof Int32Value i) number = BigDecimal.valueOf(i.value());
          else if (value instanceof Int64Value i) number = BigDecimal.valueOf(i.value());
          else throw new IllegalArgumentException("ATTRIBUTE_TYPE/" + asset + "/" + name);
          values.put("$" + name, number);
        });
        for (var formula : formulas) {
          try {
            formula.evaluate(values);
          } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("FIXED_DIVISOR/" + asset + "/" + formula.id());
          }
        }
        for (String name : attributes.keySet()) {
          if (positive.contains(name))
            check(values.get("$" + name).signum() > 0, "POSITIVE_ATTRIBUTE/" + asset + "/" + name);
        }
        result.put(asset, Map.copyOf(values));
      }
      return Map.copyOf(result);
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = Spec.parse(config);
    String kind = text(config.value(), "kind");
    var input = new ArrayList<PortContract.FieldRequirement>();
    spec.inputs().forEach((name, unit) -> input.add(number(name, unit, true)));
    input.add(new PortContract.FieldRequirement("sampleGroup", STRING, false));
    if (kind.equals("ROW")) {
      input.add(new PortContract.FieldRequirement("fieldTimes", TIMES, false));
      input.add(new PortContract.FieldRequirement("changedRoles", STRINGS, false));
      input.add(new PortContract.FieldRequirement("fieldErrors", STRINGS, false));
    }
    var output = new ArrayList<PortContract.FieldRequirement>();
    spec.retained().forEach(name -> output.add(number(name, spec.inputs().get(name), true)));
    spec.formulas().forEach(formula -> output.add(number(formula.id(), formula.unit(), true)));
    return new PortShape(List.of(port("input", true, kind, input), row(output)));
  }

  @Override ResolvedNode bind(ResolveContext context, ConfigView config, InputContracts inputs) {
    requireEdge(inputs, "input", config.value());
    var upstream = inputs.byPort().get("input").get(0).contract().fields();
    var spec = Spec.parse(config);
    var actual = new HashSet<>(upstream.keySet());
    actual.removeAll(RESERVED);
    check(actual.equals(spec.inputs().keySet()), "INPUT_FIELDS_CHANGED");

    var snapshot = spec.attributes().isEmpty() ? null : FrozenAssets.require(config, context.resources(), "readAttributes");
    spec.freeze(snapshot);
    return plan(context, config, List.of(), snapshot, false, upstream);
  }

  @Override public Compute create(ResolvedNode node, OperatorContext context) {
    var spec = Spec.parse(node.canonicalConfig());
    var snapshot = spec.attributes().isEmpty() ? null : FrozenAssets.load(node, context, "readAttributes");
    return new Compute(context, spec, spec.freeze(snapshot));
  }

  public record Compute(OperatorContext context, Spec spec, Map<String, Map<String, BigDecimal>> frozen)
      implements SamplingGroupOperator {
    public void open() {}
    public void close() {}

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      requireGroup(context, group);
      check(group.inputs().size() == 1 && group.inputs().get(0).inputPortId().equals("input"), "ONE_ROW_REQUIRED");
      evaluate(group.inputs().get(0).event(), output);
    }

    /** 按输入行计算，独立于宿主的报文或计划时间调度。 */
    void evaluate(EventRecord event, OutputCollector output) {
      var groupId = new Identity(text(event.payload(), "sampleGroup"));
      check(event.entityKey().equals(context.current().businessKey()), "ASSET_MISMATCH");
      var values = new HashMap<String, BigDecimal>();
      if (!frozen.isEmpty()) {
        var asset = ((TextValue) event.entityKey()).value();
        var attrs = frozen.get(asset);
        check(attrs != null, "UNKNOWN_ASSET/" + asset);
        values.putAll(attrs);
      }

      var payload = event.payload();
      var fields = new LinkedHashMap<String, PublicValue>();
      var times = new ArrayList<PublicValue>();
      var errors = new ArrayList<PublicValue>();
      if (payload.values().get("fieldErrors") instanceof ListValue previous) errors.addAll(previous.values());
      for (var id : spec.inputs().keySet()) {
        var input = payload.field(id).value();
        if (input instanceof Float64Value f) values.put(id, BigDecimal.valueOf(f.value()));
        else check(input instanceof NullValue, "INPUT_TYPE/" + id);
        if (spec.retained().contains(id)) {
          fields.put(id, input);
          times.add(fieldTime(id, original(event, id)));
        }
      }

      for (var formula : spec.formulas()) {
        var at = formula.expression().references().stream().filter(name -> !name.startsWith("$"))
            .map(name -> original(event, name)).max(Comparator.comparing(TimestampValue::instant)).orElseThrow();
        times.add(fieldTime(formula.id(), at));
        try {
          var value = formula.evaluate(values);
          if (value == null) throw new ArithmeticException("OPERAND_UNAVAILABLE");
          if (!Double.isFinite(value.doubleValue())) throw new ArithmeticException("OVERFLOW");
          fields.put(formula.id(), new Float64Value(value.doubleValue()));
        } catch (ArithmeticException invalid) {
          fields.put(formula.id(), NullValue.INSTANCE);
          errors.add(new TextValue(formula.id() + "/" + invalid.getMessage()));
          context.diagnose(diagnostic(invalid.getMessage(), formula.id(), Diagnostic.Phase.CONTRACT));
        }
      }
      fields.put("fieldTimes", new ListValue(times));
      fields.put("fieldErrors", new ListValue(errors));
      fields.put("changedRoles", payload.values().getOrDefault("changedRoles",
          new ListValue(spec.inputs().keySet().stream().<PublicValue>map(TextValue::new).toList())));
      fields.put("sampleGroup", new TextValue(groupId.value()));
      output.emit("row", new OutputRecord("ROW", event.entityKey(), event.eventTime(), new ObjectValue(fields),
          new Quality(Set.of("DERIVED"), null, List.of(groupId)), new RecordChange.Append()));
    }
  }
}
