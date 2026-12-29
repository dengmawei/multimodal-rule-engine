package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.plan.*;
import java.util.*;

import static io.gewu.platform.control.domain.RunTransfer.require;

/** 只接收独立受信来源登记的前缀证明。运行请求不能提交进度，不能用控制时钟代替成员证明。 */
public final class MeterDispatch {
  private MeterDispatch() {}

  public record Approval(String spaceId, String operationId, String fingerprint, String snapshotDigest,
                         String sourceTopicId, long nextOffset, Map<String, String> deviceIssuers,
                         List<MeterChannel.Mark> marks, Map<String, String> cutoffIssuers,
                         List<MeterChannel.Cutoff> cutoffs, long expiresAtMillis) {
    public Approval {
      deviceIssuers = Map.copyOf(deviceIssuers);
      marks = List.copyOf(marks);
      cutoffIssuers = Map.copyOf(cutoffIssuers);
      cutoffs = List.copyOf(cutoffs);
      for (var cut : cutoffs)
        require(cut.issuer().equals(cutoffIssuers.get(cut.stage())), "CUTOFF_ISSUER_MISMATCH");
      new PackageDigest(snapshotDigest);
      require(!marks.isEmpty(), "TRUSTED_PROGRESS_REQUIRED");
      for (var mark : marks)
        require(mark.issuer().equals(deviceIssuers.get(mark.device())), "MARKER_ISSUER_MISMATCH");
    }
  }

  static Approval approved(Approval[] grants, Scope scope, SamplingChannel.Storage storage) {
    var rows = Arrays.stream(grants).filter(row -> scope.space().value().equals(row.spaceId())
        && scope.run().value().equals(row.operationId()) && storage.planFingerprint().equals(row.fingerprint())
        && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    require(rows.size() == 1 && MeterPlan.RULE.equals(scope.rules()), "TRUSTED_PROGRESS_REQUIRED");
    return rows.get(0);
  }

  /** 签发前将两条报告支路各自的已发布日历交给移交核验。共用资源也不能合并视图。 */
  static List<Branch> calendars(ExecutionPlan plan) {
    if (!MeterPlan.uses(plan)) return List.of();
    var calendar = MeterAdmission.calendar(plan);
    var branches = new ArrayList<Branch>();
    for (var spec : plan.nodes()) {
      var snapshot = spec.resourceSnapshots().get(calendar.ref().resourceId());
      if (snapshot == null) continue;
      var node = spec.resolved().nodeId();
      var view = switch (node.value()) {
        case "shift" -> ProductionCalendar.View.SHIFT;
        case "day" -> ProductionCalendar.View.NATURAL_DAY;
        default -> throw new Refused("CALENDAR_BINDING_MISMATCH");
      };
      require(snapshot.kind() == ResourceSnapshot.Kind.CALENDAR, "CALENDAR_BINDING_MISMATCH");
      branches.add(new Branch(node, snapshot.contentDigest(), calendar, Set.of(view)));
    }
    require(branches.size() == 2, "CALENDAR_BRANCH_MISSING");
    return List.copyOf(branches);
  }

  static MeterChannel.Start issue(SamplingLifecycle.Ready ready, WorkerPreparation.Receipt receipt,
      State state, SamplingChannel.Storage route, Approval approval, long until) {
    var command = ready.command();
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    require(MeterPlan.uses(command.plan()) && route.runId().equals(command.runScope())
        && command.spaceId().equals(route.spaceId())
        && command.plan().planFingerprint().value().equals(route.planFingerprint())
        && approval.snapshotDigest().equals(snapshot.ref().contentDigest().value()), "METER_SOURCE_MISMATCH");

    var start = new MeterChannel.Start(ready.worker().identity(), receipt, EventDispatch.storage(command, route),
        EventDispatch.writers(ready, state), Math.min(until, approval.expiresAtMillis()),
        approval.sourceTopicId(), approval.nextOffset(), approval.marks(), approval.cutoffs());
    start.requireSource(snapshot);
    checkPeriods(command.plan(), start);
    return start;
  }

  /** 每条派生支路从发布日历起点逐段核实，不能跳过历史班次，也不能复用另一支的截止。 */
  private static void checkPeriods(ExecutionPlan plan, MeterChannel.Start start) {
    var calendar = MeterAdmission.calendar(plan);
    var periods = new HashMap<List<String>, Long>();
    for (var cut : start.cutoffs()) {
      var key = List.of(cut.member(), cut.stage());
      var view = cut.stage().equals("shift") ? ProductionCalendar.View.SHIFT : ProductionCalendar.View.NATURAL_DAY;
      var interval = calendar.at(view, periods.getOrDefault(key, calendar.startMillis())).orElseThrow();
      var config = plan.nodes().get(MeterPlan.IDS.indexOf(cut.stage())).resolved().canonicalConfig().value();
      var delay = (PublicValue.DecimalValue) config.values().get("delayMillis");
      require(interval.period().endMillis() == cut.throughMillis()
          && Math.addExact(cut.throughMillis(), delay.value().longValueExact()) == cut.plannedMillis()
          && cut.plannedMillis() < start.until(), "METER_CUTOFF_MISMATCH");
      periods.put(key, cut.throughMillis());
    }
  }
}
