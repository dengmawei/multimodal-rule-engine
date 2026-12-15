package io.gewu.examples.mode;

import static io.gewu.examples.mode.ModeContracts.required;
import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

import io.gewu.platform.contracts.FixedCalendar;
import io.gewu.platform.contracts.FixedCalendar.Period;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.IntervalCoverageContract.Address;
import io.gewu.platform.contracts.IntervalCoverageContract.CoverageBoundary;
import io.gewu.platform.contracts.IntervalCoverageContract.Mode;
import io.gewu.platform.contracts.IntervalCoverageContract.ModeInterval;
import io.gewu.platform.contracts.IntervalCoverageContract.Prefix;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工况时长按确切交集累计，周期只有在业务 coverage 到达末端后才能发出。 */
public final class ModeDurationAggregate {
  private static final String PROGRESS = "duration-coverage-progress";
  private static final String AMOUNTS = "period-mode-duration";
  private static final String RECEIPT = "mode-interval-receipt";
  private static final ValueType PROGRESS_TYPE = new ValueType.ObjectType(Map.of(
      "explained", required(INT64), "closed", required(INT64)));
  private static final ValueType AMOUNTS_TYPE = new ValueType.ObjectType(Map.of(
      "IDLE", required(INT64), "RUNNING", required(INT64), "FAULT", required(INT64), "UNKNOWN", required(INT64)));

  private ModeDurationAggregate() {}

  public static final class Planner extends ModePlanner {
    public Planner() {
      super(IntervalCoverageContract.modeContract(), ModeContracts.REPORT, ModeSettings.CALENDAR_FIELDS, false);
    }

    @Override List<StateDescriptor> states(Identity nodeId) {
      return List.of(state(nodeId, PROGRESS, PROGRESS_TYPE, null, 256),
          state(nodeId, AMOUNTS, AMOUNTS_TYPE, STRING, 512), state(nodeId, RECEIPT, STRING, STRING, 128));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var settings = new ModeSettings(node.canonicalConfig());
      var scope = settings.range();
      var periods = FixedCalendar.read(settings.calendar(context.resources()).description())
          .periods().stream().filter(scope::intersects).toList();
      return new Aggregate(node, context, scope, settings.identity("coverageDomain"), periods);
    }
  }

  private static final class Aggregate extends ModeOperator.Managed implements WatermarkAware {
    private final ModeSettings.Range range;
    private final Identity domain;
    private final List<Period> periods;

    Aggregate(ResolvedNode node, OperatorContext context, ModeSettings.Range range, Identity domain, List<Period> periods) {
      super(node, context);
      this.range = range;
      this.domain = domain;
      this.periods = periods;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var event = input.event();
      requireKey(event.entityKey());
      var entry = IntervalCoverageContract.readMode(event);
      if (!address().equals(entry.address())) throw new IllegalArgumentException("MODE_COVERAGE_DOMAIN_MISMATCH");

      var before = prefix();
      if (entry instanceof ModeInterval interval) {
        acceptInterval(before, interval);
      } else {
        acceptBoundary(before, (CoverageBoundary) entry, output);
      }
    }

    @Override public void onWatermark(WatermarkEvent event, OutputCollector output) {
      if (event.terminal() && (millis(event.analysisEnd()) != range.end()
          || millis(prefix().closedThrough()) != range.end())) {
        throw new IllegalStateException("MODE_END_WITH_UNEXPLAINED_RANGE");
      }
    }

    private void acceptInterval(Prefix before, ModeInterval interval) {
      long start = millis(interval.start());
      long end = millis(interval.end());
      var receipt = state(RECEIPT).inNamespace(new TextValue(interval.intervalId().value()));
      var proof = new TextValue(start + "/" + end + "/" + interval.mode().name());
      var existing = read(receipt);
      if (existing != null) {
        if (!proof.equals(existing)) throw new IllegalArgumentException("MODE_INTERVAL_ID_CONTENT_CONFLICT");
        return;
      }
      var next = before.accept(interval);

      for (var period : periods) {
        long from = Math.max(start, range.startOf(period));
        long to = Math.min(end, range.endOf(period));
        if (to <= from) continue;

        var amounts = amountsState(period);
        var totals = readAmounts(amounts);
        var mode = interval.mode();
        totals.put(mode, Math.addExact(totals.get(mode), to - from));
        var payload = new LinkedHashMap<String, PublicValue>();
        totals.forEach((category, duration) -> payload.put(category.name(), new Int64Value(duration)));
        amounts.update(new ObjectValue(payload));
      }

      // 业务身份、各周期累计和解释前沿一并提交。重复区间不能二次累计。
      receipt.update(proof);
      save(next);
    }

    private void acceptBoundary(Prefix before, CoverageBoundary boundary, OutputCollector output) {
      var next = before.accept(boundary);
      long previous = millis(before.closedThrough());
      long through = millis(next.closedThrough());
      if (previous == through) return;

      for (var period : periods) {
        long cutoff = range.endOf(period);
        if (previous < cutoff && cutoff <= through) {
          var amounts = amountsState(period);
          output.emit("out", report(period, readAmounts(amounts), millis(boundary.publicationTime())));
          amounts.clear();
        }
      }
      save(next);
    }

    private io.gewu.platform.contracts.OutputRecord report(Period period, Map<Mode, Long> durations, long publication) {
      long start = range.startOf(period);
      long end = range.endOf(period);
      long idle = durations.get(Mode.IDLE);
      long running = durations.get(Mode.RUNNING);
      long fault = durations.get(Mode.FAULT);
      long unknown = durations.get(Mode.UNKNOWN);
      long valid = Math.addExact(Math.addExact(idle, running), fault);
      long total = end - start;
      if (Math.addExact(valid, unknown) != total) throw new IllegalStateException("MODE_DURATION_NOT_CONSERVED");
      String quality = unknown != 0 || start != period.startMillis() || end != period.endMillis() ? "PARTIAL" : "GOOD";
      return record("periodModeReport", device(), publication, Map.ofEntries(
          Map.entry("periodId", new TextValue(period.periodId())), Map.entry("coverageDomain", new TextValue(domain.value())),
          Map.entry("start", timestamp(start)), Map.entry("end", timestamp(end)), Map.entry("closedThrough", timestamp(end)),
          Map.entry("idleMillis", new Int64Value(idle)), Map.entry("runningMillis", new Int64Value(running)),
          Map.entry("faultMillis", new Int64Value(fault)), Map.entry("unknownMillis", new Int64Value(unknown)),
          Map.entry("validMillis", new Int64Value(valid)), Map.entry("totalMillis", new Int64Value(total)),
          Map.entry("validRatio", ratio(valid, total)), Map.entry("runningRatio", ratio(running, total)),
          Map.entry("completeness", new TextValue(quality))), quality, new RecordChange.Append());
    }

    private static DecimalValue ratio(long numerator, long denominator) {
      return new DecimalValue(BigDecimal.valueOf(numerator).divide(BigDecimal.valueOf(denominator), 8, RoundingMode.HALF_UP));
    }

    private StateAccess.ValueState amountsState(Period period) {
      return state(AMOUNTS).inNamespace(new TextValue(period.periodId()));
    }

    private static Map<Mode, Long> readAmounts(StateAccess.ValueState state) {
      var totals = new EnumMap<Mode, Long>(Mode.class);
      var prior = (ObjectValue) read(state);
      for (var mode : Mode.values()) totals.put(mode, prior == null ? 0 : number(prior, mode.name()));
      return totals;
    }

    private Address address() { return new Address(device(), domain); }

    private Prefix prefix() {
      var stored = (ObjectValue) read(state(PROGRESS));
      return stored == null ? new Prefix(timestamp(range.start()), timestamp(range.end()))
          : new Prefix(timestamp(range.end()), timestamp(number(stored, "explained")),
              timestamp(number(stored, "closed")), address());
    }

    private void save(Prefix latest) {
      state(PROGRESS).update(new ObjectValue(Map.of("explained", new Int64Value(millis(latest.explainedThrough())),
          "closed", new Int64Value(millis(latest.closedThrough())))));
    }
  }
}
