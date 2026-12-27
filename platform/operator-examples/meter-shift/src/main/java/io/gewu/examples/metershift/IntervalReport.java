package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.IntervalCoverageContract.*;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.ReportLedger.*;
import static io.gewu.examples.metershift.ReportPlanner.*;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.RUNTIME_CLOCK;

/** 一个节点只结一种视图。已定稿前缀只前进，迟到依据走独立核对记录，不修改历史结果。 */
public final class IntervalReport implements Operator, TimerAwareV2 {
  private static final Identity DEADLINE = new Identity("period-cutoff");

  public static final class Factory implements OperatorFactory {
    @Override public IntervalReport create(ResolvedNode node, OperatorContext context) {
      var plan = ReportCalendar.bind(node.canonicalConfig().value(), context.resources());
      if (!plan.dependencies().equals(node.fixedDependencies()))
        throw new IllegalArgumentException("REPORT_RESOURCE_CHANGED");
      return new IntervalReport(node, context, plan);
    }
  }

  private final OperatorContext context;
  private final ReportCalendar plan;
  private final StateAccess.ValueState cursor;
  private final StateAccess.MapState periods;

  private IntervalReport(ResolvedNode node, OperatorContext context, ReportCalendar plan) {
    this.context = context;
    this.plan = plan;
    cursor = context.state().value(node.stateDescriptors().get(0));
    periods = context.state().map(node.stateDescriptors().get(1));
  }

  @Override public void open() {}
  @Override public void close() {}

  @Override public void onEvent(InputEvent input, OutputCollector out) {
    var entry = IntervalCoverageContract.read(input.event());
    if (!input.event().entityKey().equals(context.current().businessKey())
        || !plan.points().contains(entry.address().device().value())
        || !entry.address().coverageDomain().equals(plan.domain()))
      throw new IllegalArgumentException("REPORT_METER_MISMATCH");

    var stored = cursor.read();
    var current = Position.load(stored, plan.calendar().startMillis());
    Position next;
    if (entry instanceof QuantityInterval interval) {
      if (!plan.unit().equals(interval.unit())) throw new IllegalArgumentException("REPORT_UNIT_MISMATCH");
      next = current.accept(interval, plan.calendar().expiresAtMillis());
      if (next == current) return;
      allocate(interval, current.next(), out);
    } else {
      long end = millis(((CoverageBoundary) entry).closedThrough());
      if (end < plan.calendar().startMillis()) throw new IllegalArgumentException("REPORT_BEFORE_CALENDAR");
      next = current.close(end);
      if (stored.present() && next == current) return;
    }

    // 期初可由宿主按已知点集投递起点边界，即使整期未收到右端也要定稿不可用。
    if (!stored.present()) schedule(current.next());
    cursor.update(next.encode());
  }

  private void allocate(QuantityInterval interval, long next, OutputCollector out) {
    long start = millis(interval.start());
    long end = millis(interval.end());
    boolean unknown = interval.certainty() == Certainty.UNKNOWN;
    boolean split = end > plan.window(start).period().endMillis();
    // 上游每对可信端点已经形成独立原段。单向非负零是唯一可跨缺失边界直接确认的量。
    boolean unallocated = split && !unknown && interval.quantity().signum() != 0;
    var ids = new ArrayList<PublicValue>();
    for (long from = start; from < end; ) {
      if (ids.size() == MAX_PERIODS_PER_INTERVAL) throw new IllegalStateException("REPORT_SPAN_LIMIT");
      var period = plan.window(from).period();
      long to = Math.min(end, period.endMillis());
      var key = text(period.periodId());
      ids.add(key);
      if (to > next) {
        var totals = ReportLedger.load(periods.get(key));
        if (unknown || unallocated) {
          totals = totals.gap(from, to, unknown ? interval.reason() : "UNALLOCATED", interval.intervalId());
        } else {
          totals = totals.add(from, to, interval.quantity());
        }
        periods.put(key, totals.encode());
      }
      from = to;
    }

    // 每个统计视图每笔原段只发一条依据。已定稿的缺口也能由 periodIds 反查，不向两班复制整段量。
    if (!unknown && !unallocated && end > next) return;
    var category = unknown ? "UNKNOWN" : unallocated ? "UNALLOCATED" : "AFTER_CUTOFF";
    var fields = common(start, end, interval.intervalId().value());
    fields.put("intervalId", text(interval.intervalId().value()));
    fields.put("category", text(category));
    fields.put("reason", text(unknown ? interval.reason() : unallocated ? "MISSING_BOUNDARY" : "FINALIZED"));
    fields.put("quantity", decimal(interval.quantity()));
    fields.put("periodIds", new ListValue(ids));
    out.emit("out", output(EVIDENCE, context.current().businessKey(), context.current().processingTime(),
        object(fields), unknown ? "UNKNOWN" : "GOOD"));
  }

  private void schedule(long at) {
    if (at >= plan.calendar().expiresAtMillis()) return;
    var period = plan.window(at).period();
    context.managedTime().register(DEADLINE, RUNTIME_CLOCK, Math.addExact(period.endMillis(), plan.delay()),
        text(period.periodId()));
  }

  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector out) {
    var current = Position.load(cursor.read(), plan.calendar().startMillis());
    var window = plan.window(current.next());
    var period = window.period();
    var key = text(period.periodId());
    long cutoff = Math.addExact(period.endMillis(), plan.delay());
    if (!key.equals(timer.payload()) || timer.action().dueMillis() != cutoff)
      throw new IllegalStateException("REPORT_CUTOFF_MISMATCH");
    if (current.closed() != current.explained()) throw new IllegalStateException("REPORT_BOUNDARY_REQUIRED");

    var totals = ReportLedger.load(periods.get(key));
    long end = Math.min(period.endMillis(), plan.calendar().expiresAtMillis());
    totals = totals.gap(period.startMillis(), current.next(), "OUTSIDE_CALENDAR", null)
        .gap(Math.max(current.closed(), current.next()), end, "MISSING_RIGHT_ENDPOINT", null)
        .gap(end, period.endMillis(), "OUTSIDE_CALENDAR", null);
    long expected = Math.subtractExact(period.endMillis(), period.startMillis());
    boolean complete = totals.gaps().isEmpty() && totals.covered() == expected;
    String status = complete ? "COMPLETE" : totals.covered() == 0 ? "UNAVAILABLE" : "PARTIAL";

    var fields = common(period.startMillis(), period.endMillis(), period.periodId());
    fields.put("periodId", key);
    fields.put("periodKind", text(window.view() == View.SHIFT
        ? plan.calendar().shiftAt(current.next()).orElseThrow().kind().name() : window.view().name()));
    fields.put("date", text(window.date().toString()));
    fields.put("cutoff", new Int64Value(cutoff));
    fields.put("knownQuantity", decimal(totals.covered() == 0 ? null : totals.quantity()));
    fields.put("totalQuantity", decimal(complete ? totals.quantity() : null));
    fields.put("expectedMillis", new Int64Value(expected));
    fields.put("coveredMillis", new Int64Value(totals.covered()));
    fields.put("gaps", new ListValue(totals.gaps()));
    fields.put("completeness", text(status));

    // 定稿、释放开放状态和下次截止属于一个候选。原批结果未知时须由宿主冻结并查证。
    periods.remove(key);
    cursor.update(new Position(end, current.explained(), current.closed(), current.receipts()).encode());
    schedule(end);
    out.emit("out", output(FINAL, context.current().businessKey(), time(timer.observedAtMillis()),
        object(fields), complete ? "GOOD" : status));
  }

  private Map<String, PublicValue> common(long start, long end, String source) {
    var ref = plan.calendar().ref();
    var fields = new TreeMap<String, PublicValue>();
    fields.put("coverageDomain", text(plan.domain().value()));
    fields.put("unit", text(plan.unit()));
    fields.put("calendarId", text(ref.resourceId().value()));
    fields.put("calendarVersion", text(ref.version().value()));
    fields.put("view", text(plan.view().name()));
    fields.put("zoneId", text(plan.calendar().zoneId()));
    fields.put("start", new Int64Value(start));
    fields.put("end", new Int64Value(end));
    fields.put("revision", new Int64Value(1));
    fields.put("resultId", text(ReportCalendar.digest(context.runScope().value(), context.nodeId().value(),
        ((TextValue) context.current().businessKey()).value(), plan.domain().value(), plan.unit(),
        ref.resourceId().value(), ref.version().value(), plan.view().name(), source,
        Long.toString(start), Long.toString(end))));
    return fields;
  }
}
