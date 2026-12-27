package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.window.WindowSpec.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 有序交接后的组键状态。每个窗口保留尚未凑齐的截面，只有全员明确结束才释放。 */
public final class SameWindow extends WindowPlan {
  public SameWindow() { super(true); }

  @Override ValueType.ObjectType stateSchema(WindowSpec spec) {
    var window = shape(Map.of("start", INT64, "revision", INT64, "published", INT64,
        "rows", new ValueType.ArrayType(resultSchema(false))));
    return shape(Map.of("through", INT64, "windows", new ValueType.ArrayType(window)));
  }

  @Override void validate(ObjectValue config) {
    new Identity(str(config, "relation"));
    long count = option(config, "minimumMembers", 0);
    long percent = option(config, "memberPercent", count == 0 ? 100 : 0);
    require(count >= 0 && percent >= 0 && percent <= 100 && (count > 0) != (percent > 0), "MEMBER_THRESHOLD");
  }

  private record Roster(String group, List<String> members, ResourceSnapshot relation) {}

  private Roster roster(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    var id = new Identity(str(config, "relation"));
    var relation = resources.get(id);
    require(relation != null && relation.resourceId().equals(id) && relation.kind() == ResourceSnapshot.Kind.RELATION
        && relation.permittedActions().contains("readMembers"), "RELATION_DENIED");
    var description = relation.description();
    require(description.values().get("members") instanceof ObjectValue, "WINDOW_MEMBERS_REQUIRED");
    var members = ((ObjectValue) description.values().get("members")).values().keySet().stream().sorted().toList();
    require(!members.isEmpty() && members.size() <= 16
        && members.size() >= option(config, "minimumMembers", 0), "WINDOW_MEMBER_LIMIT");
    members.forEach(Identity::new);
    return new Roster(new Identity(str(description, "group")).value(), members, relation);
  }

  @Override Map<Identity, PackageDigest> dependencies(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    var relation = roster(config, resources).relation();
    return Map.of(relation.resourceId(), relation.contentDigest());
  }

  @Override public Association create(ResolvedNode node, OperatorContext context) {
    var config = node.canonicalConfig();
    require(dependencies(config.value(), context.resources()).equals(node.fixedDependencies()), "RELATION_CHANGED");
    return new Association(context, read(config, true), roster(config.value(), context.resources()),
        context.state().value(node.stateDescriptors().get(0)));
  }

  private record Association(OperatorContext context, WindowSpec spec, Roster roster, StateAccess.ValueState state)
      implements Operator, TimerAwareV2 {
    @Override public void open() {}
    @Override public void close() {}
    @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
      throw new IllegalStateException("MEMBER_COMPLETION_REQUIRED");
    }

    private void check(EventRecord event) {
      var row = event.payload();
      long start = num(row, "start"), end = num(row, "end"), at = num(row, "asOf");
      require(context.current().businessKey().equals(new TextValue(roster.group))
          && roster.members.contains(str(row, "object")) && event.entityKey().equals(row.values().get("object"))
          && str(row, "definition").equals(spec.definition()) && spec.floor(start) == start && start >= spec.first()
          && Math.addExact(start, spec.width()) == end && start < at && at <= end
          && event.eventTime().instant().equals(java.time.Instant.ofEpochMilli(at))
          && str(row, "stage").equals(at == end ? "FINAL" : "UPDATE")
          && (at == end || spec.refresh() > 0 && (at - start) % spec.refresh() == 0)
          && num(row, "revision") > 0 && event.change() instanceof RecordChange.Upsert change
          && change.revision().value().equals(Long.toString(num(row, "revision")))
          && change.resultKey().value().equals(str(row, "resultId")), "WINDOW_MEMBER_MISMATCH");
      long denominator = num(row, "denominator");
      boolean eligible = spec.held() ? denominator > 0 && denominator * 100 >= (at - start) * spec.coverage()
          : denominator >= spec.minimum();
      require(denominator >= 0 && (spec.held() ? denominator <= at - start
          && num(row, "coveredMillis") == denominator && num(row, "requiredMillis") == at - start
          : num(row, "count") == denominator)
          && event.quality().flags().equals(Set.of(eligible ? "GOOD" : "UNAVAILABLE"))
          && row.values().get("mean").equals(eligible
              ? mean(((DecimalValue) row.values().get("numerator")).value(), denominator) : NullValue.INSTANCE),
          "WINDOW_DENOMINATOR_MISMATCH");
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      check(input.event());
      var incoming = input.event().payload();
      long start = num(incoming, "start"), at = num(incoming, "asOf"), end = num(incoming, "end");
      String member = str(incoming, "object");
      var windows = new TreeMap<Long, ObjectValue>();
      long through = spec.first();
      var saved = state.read();
      if (saved.present()) {
        var cursor = (ObjectValue) saved.value();
        through = num(cursor, "through");
        for (var raw : list(cursor, "windows")) {
          var window = (ObjectValue) raw;
          windows.put(num(window, "start"), window);
        }
      }

      var window = windows.get(start);
      if (window == null && start < through) return;
      long published = window == null ? start : num(window, "published");
      long revision = window == null ? 0 : num(window, "revision");
      var rows = window == null ? new ArrayList<PublicValue>() : new ArrayList<>(list(window, "rows"));
      for (var raw : rows) {
        var old = (ObjectValue) raw;
        if (!str(old, "object").equals(member)) continue;
        require(str(old, "resultId").equals(str(incoming, "resultId")), "MEMBER_ID_CHANGED");
        long diff = Long.compare(num(incoming, "revision"), num(old, "revision"));
        if (diff == 0) {
          require(old.equals(incoming), "MEMBER_REVISION_CONFLICT");
          return;
        }
        if (diff < 0 || num(old, "asOf") == end) return;
        require(at >= num(old, "asOf"), "MEMBER_CUTOFF_REGRESSION");
      }
      if (at < published) return;
      rows.removeIf(raw -> member.equals(str((ObjectValue) raw, "object")) && num((ObjectValue) raw, "asOf") == at);
      rows.add(incoming);

      // 不把两份最新但不同截至的结果拼在一起。原贡献被替换后从该截面重新等权计算，包含撤回。
      var slice = rows.stream().map(ObjectValue.class::cast).filter(row -> num(row, "asOf") == at)
          .sorted(Comparator.comparing(row -> str(row, "object"))).toList();
      if (slice.size() == roster.members.size()) {
        revision = Math.incrementExact(revision);
        emit(context, spec, start, at, revision, statistics(slice), "windowGroup", output);
        published = at;
        rows.removeIf(raw -> num((ObjectValue) raw, "asOf") < at);
      }

      windows.put(start, new ObjectValue(Map.of("start", new Int64Value(start), "published", new Int64Value(published),
          "revision", new Int64Value(revision), "rows", new ListValue(rows))));
      // 邻窗可先完成，连续完成后才推进防重前沿。保留最近完整窗用于检测同版冲突。
      while (windows.containsKey(through)
          && num(windows.get(through), "published") == Math.addExact(through, spec.width())) {
        windows.headMap(through).clear();
        through += spec.width();
      }
      state.update(new ObjectValue(Map.of("through", new Int64Value(through),
          "windows", new ListValue(new ArrayList<>(windows.values())))));
    }

    private Map<String, PublicValue> statistics(List<ObjectValue> slice) {
      long count = 0, partial = 0;
      BigDecimal sum = BigDecimal.ZERO, divisor = BigDecimal.ONE;
      for (var member : slice) {
        long denominator = num(member, "denominator");
        if (spec.held() && denominator < num(member, "requiredMillis")) partial++;
        if (member.values().get("mean") == NullValue.INSTANCE) continue;
        // 累积原始分数，最终只舍入一次。覆盖长的成员不额外加权。
        var numerator = ((DecimalValue) member.values().get("numerator")).value();
        var weight = BigDecimal.valueOf(denominator);
        sum = sum.multiply(weight).add(numerator.multiply(divisor));
        divisor = divisor.multiply(weight);
        count++;
      }

      var config = context.config().value();
      long minimum = option(config, "minimumMembers", 0);
      boolean enough = minimum > 0 ? count >= minimum : count * 100 >= slice.size() * option(config, "memberPercent", 100);
      var fields = new TreeMap<String, PublicValue>();
      fields.put("members", new ListValue(new ArrayList<>(slice)));
      fields.put("relationDigest", new TextValue(roster.relation.contentDigest().value()));
      fields.put("participating", new Int64Value(count));
      fields.put("expected", new Int64Value(slice.size()));
      fields.put("partialCoverage", new Int64Value(partial));
      fields.put("mean", enough ? decimal(sum.divide(divisor.multiply(BigDecimal.valueOf(count)),
          MEAN.scale(), java.math.RoundingMode.HALF_UP)) : NullValue.INSTANCE);
      fields.put("reason", new TextValue(!enough ? "LOW_PARTICIPATION" : count < slice.size() ? "PARTIAL" : "OK"));
      return fields;
    }
  }
}
