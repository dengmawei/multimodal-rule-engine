package io.gewu.examples.metershift;

import io.gewu.platform.contracts.FixedCalendar.Period;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.IntervalCoverageContract.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.examples.metershift.MeterContracts.required;
import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** coverage 是唯一允许结算班次的进度。普通 W 只描述输入时间进度。 */
public final class IntervalAggregate {
  private static final String PROGRESS = "interval-coverage-progress";
  private static final String RECEIPT = "interval-business-receipt";
  private static final String TOTALS = "period-quantity-accumulator";
  private static final int MAX_INTERVALS = 192;
  private static final ValueType.ObjectType PROGRESS_TYPE = new ValueType.ObjectType(Map.of(
      "explained", required(INT64), "closed", required(INT64), "accepted", required(INT32)));
  private static final ValueType.ObjectType TOTALS_TYPE = new ValueType.ObjectType(Map.of(
      "known", required(MeterContracts.QUANTITY),
      "unknown", required(new ValueType.ArrayType(MeterContracts.RANGE)),
      "unallocated", required(new ValueType.ArrayType(MeterContracts.UNALLOCATED))));

  private IntervalAggregate() {}

  public static final class Planner extends MeterPlanner {
    public Planner() {
      super(IntervalCoverageContract.contract(), Map.of("out", MeterContracts.REPORT),
          union(MeterConfiguration.CALENDAR_SETTINGS, Set.of("intervalUnit")),
          union(STATE_CAPABILITIES, Set.of("BUSINESS_COVERAGE_V1")));
    }

    @Override void validate(MeterConfiguration settings) {
      settings.range();
      settings.identity("intervalUnit");
      settings.identity("calendarId");
      settings.identity("coverageDomain");
    }

    @Override List<StateDescriptor> states(Identity nodeId) {
      return List.of(managed(nodeId, PROGRESS, PROGRESS_TYPE, null, 1_024),
          managed(nodeId, RECEIPT, STRING, STRING, 128), managed(nodeId, TOTALS, TOTALS_TYPE, STRING, 16_384));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var settings = new MeterConfiguration(node.canonicalConfig());
      var scope = settings.range();
      var periods = settings.calendar(context.resources()).calendar().periods().stream().filter(scope::intersects).toList();
      return new Aggregate(node, context, periods, scope, settings.identity("coverageDomain"),
          settings.identity("intervalUnit").value());
    }
  }

  private record Progress(Prefix prefix, int accepted) {}

  private static final class Aggregate extends MeterOperator.Managed implements WatermarkAware {
    private final List<Period> periods;
    private final MeterConfiguration.Range range;
    private final Identity domain;
    private final String unit;

    Aggregate(ResolvedNode node, OperatorContext context, List<Period> periods, MeterConfiguration.Range range,
        Identity domain, String unit) {
      super(node, context);
      this.periods = periods;
      this.range = range;
      this.domain = domain;
      this.unit = unit;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      requireKey(input.event().entityKey());
      var entry = IntervalCoverageContract.read(input.event());
      var address = address();
      if (!address.equals(entry.address())) throw new IllegalArgumentException("INTERVAL_COVERAGE_DOMAIN_MISMATCH");

      var progress = progress(address);
      if (entry instanceof QuantityInterval interval) {
        acceptInterval(progress, interval);
      } else {
        acceptBoundary(progress, (CoverageBoundary) entry, output);
      }
    }

    @Override public void onWatermark(WatermarkEvent event, OutputCollector output) {
      if (event.terminal() && (millis(event.analysisEnd()) != range.end()
          || millis(progress(address()).prefix().closedThrough()) != range.end())) {
        throw new IllegalStateException("INTERVAL_END_WITH_UNEXPLAINED_RANGE");
      }
    }

    private void acceptInterval(Progress current, QuantityInterval interval) {
      if (!unit.equals(interval.unit())) throw new IllegalArgumentException("INTERVAL_QUANTITY_UNIT_MISMATCH");
      var receipt = state(RECEIPT).inNamespace(text(interval.intervalId().value()));
      var digest = fingerprint(interval);
      var existing = (TextValue) read(receipt);
      if (existing != null) {
        if (!digest.equals(existing.value())) throw new IllegalArgumentException("INTERVAL_ID_CONTENT_CONFLICT");
        return;
      }

      int accepted = Math.incrementExact(current.accepted());
      if (accepted > MAX_INTERVALS) throw new IllegalStateException("INTERVAL_PROOF_LIMIT");
      var next = current.prefix().accept(interval);
      for (var period : periods) {
        var totals = totals(period);
        var stored = read(totals);
        var before = stored == null ? PeriodAmounts.empty() : decode((ObjectValue) stored);
        var after = before.add(interval, period);
        if (after != before) totals.update(encode(after));
      }

      // 区间证据、累计、解释进度原子提交。coverage 遗失后重放同一区间仍只更新一次。
      receipt.update(text(digest));
      save(next, accepted);
    }

    private void acceptBoundary(Progress current, CoverageBoundary boundary, OutputCollector output) {
      var next = current.prefix().accept(boundary);
      long before = millis(current.prefix().closedThrough());
      long after = millis(next.closedThrough());
      if (before == after) return;

      for (var period : periods) {
        long cutoff = range.endOf(period);
        if (before < cutoff && cutoff <= after) {
          var state = totals(period);
          var stored = (ObjectValue) read(state);
          var amounts = stored == null ? PeriodAmounts.empty() : decode(stored);
          output.emit("out", report(period, amounts, cutoff, boundary.publicationTime()));
          state.clear();
        }
      }
      save(next, current.accepted());
    }

    private io.gewu.platform.contracts.OutputRecord report(
        Period period, PeriodAmounts amounts, long closedThrough, TimestampValue publication) {
      var outside = new ArrayList<PublicValue>();
      if (period.startMillis() < range.startOf(period)) {
        outside.add(range(new PeriodAmounts.Range(period.startMillis(), range.startOf(period), "OUTSIDE_ANALYSIS_RANGE")));
      }
      if (range.endOf(period) < period.endMillis()) {
        outside.add(range(new PeriodAmounts.Range(range.endOf(period), period.endMillis(), "OUTSIDE_ANALYSIS_RANGE")));
      }
      boolean complete = amounts.unknown().isEmpty() && outside.isEmpty();
      var details = Map.ofEntries(Map.entry("periodId", text(period.periodId())), Map.entry("coverageDomain", text(domain.value())),
          Map.entry("unit", text(unit)), Map.entry("start", time(period.startMillis())), Map.entry("end", time(period.endMillis())),
          Map.entry("closedThrough", time(closedThrough)), Map.entry("knownQuantity", decimal(amounts.known())),
          Map.entry("unknownMillis", new Int64Value(amounts.unknownMillis())),
          Map.entry("unknownRanges", new ListValue(amounts.unknown().stream().map(IntervalAggregate::range).toList())),
          Map.entry("outsideReport", new ListValue(outside)),
          Map.entry("unallocated", new ListValue(amounts.unallocated().stream().map(IntervalAggregate::unallocated).toList())),
          Map.entry("totalQuantity", complete ? decimal(amounts.known()) : NullValue.INSTANCE),
          Map.entry("completeness", text(complete ? "COMPLETE" : "PARTIAL")));
      return output(MeterContracts.REPORT_KIND, text(device().value()), publication, object(details), complete ? "GOOD" : "PARTIAL");
    }

    private Address address() {
      return new Address(device(), domain);
    }

    private Progress progress(Address address) {
      var stored = (ObjectValue) read(state(PROGRESS));
      if (stored == null) return new Progress(new Prefix(time(range.start()), time(range.end())), 0);
      return new Progress(new Prefix(time(range.end()), time(number(stored, "explained")), time(number(stored, "closed")), address),
          ((Int32Value) stored.values().get("accepted")).value());
    }

    private void save(Prefix next, int accepted) {
      state(PROGRESS).update(object(Map.of("explained", new Int64Value(millis(next.explainedThrough())),
          "closed", new Int64Value(millis(next.closedThrough())), "accepted", new Int32Value(accepted))));
    }

    private StateAccess.ValueState totals(Period period) {
      return state(TOTALS).inNamespace(text(period.periodId()));
    }
  }

  private static String fingerprint(QuantityInterval interval) {
    // 同一业务区间在另一次传递中的发布时间不是一笔新用量。键与域由独立的回调和进度绑定保护。
    String content = millis(interval.start()) + "\n" + millis(interval.end()) + "\n" + interval.certainty() + "\n"
        + (interval.quantity() == null ? "" : interval.quantity().toPlainString()) + "\n" + interval.unit() + "\n"
        + (interval.reason() == null ? "" : interval.reason());
    return PackageDigest.ofBytes(content.getBytes(StandardCharsets.UTF_8)).value();
  }

  private static PublicValue range(PeriodAmounts.Range range) {
    return object(Map.of("start", time(range.start()), "end", time(range.end()), "reason", text(range.reason())));
  }

  private static PublicValue unallocated(PeriodAmounts.Unallocated value) {
    return object(Map.of("intervalId", text(value.intervalId().value()), "start", time(value.start()), "end", time(value.end()),
        "quantity", decimal(value.quantity())));
  }

  private static ObjectValue encode(PeriodAmounts amounts) {
    return object(Map.of("known", decimal(amounts.known()),
        "unknown", new ListValue(amounts.unknown().stream().map(IntervalAggregate::range).toList()),
        "unallocated", new ListValue(amounts.unallocated().stream().map(IntervalAggregate::unallocated).toList())));
  }

  private static PeriodAmounts decode(ObjectValue stored) {
    var ranges = list(stored, "unknown").stream().map(ObjectValue.class::cast).map(value ->
        new PeriodAmounts.Range(at(value, "start"), at(value, "end"), string(value, "reason"))).toList();
    var unallocated = list(stored, "unallocated").stream().map(ObjectValue.class::cast).map(value ->
        new PeriodAmounts.Unallocated(new Identity(string(value, "intervalId")), at(value, "start"), at(value, "end"),
            amount(value, "quantity"))).toList();
    return new PeriodAmounts(amount(stored, "known"), ranges, unallocated);
  }

  private static long at(ObjectValue object, String field) {
    return millis((TimestampValue) object.values().get(field));
  }
}
