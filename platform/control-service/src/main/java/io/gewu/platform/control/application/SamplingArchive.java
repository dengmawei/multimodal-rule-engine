package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.Context;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.SamplingChannel.Input;
import io.gewu.platform.control.domain.StageProgress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 每个已核账分区仅固定末次结果和触发整报。随宿主注销，不能用后到读数重建历史。 */
final class SamplingArchive implements StageObservations.Archive, StageObservations.Sampler {
  private record Pinned(WorkbenchObservation original, DiagnosticCapture.Sample sample, Runnable authorize) {}
  private final Map<Context, Pinned> pinned = new ConcurrentHashMap<>();
  private final MultiRoleSnapshot asset;
  private final SamplingChannel.Storage storage;
  private final String source;
  private final Set<String> roles;
  private final long next;

  SamplingArchive(MultiRoleSnapshot asset, SamplingPlan.Description plan, SamplingChannel.Storage storage, long next) {
    this.asset = asset;
    this.storage = storage;
    this.next = next;
    source = plan.nodes().stream().filter(n -> n.role() == ExecutionPlan.Role.SOURCE)
        .findFirst().orElseThrow().nodeId();
    var fields = new HashSet<String>();
    asset.content().componentRoles().keySet().forEach(role -> fields.add(role.value()));
    if (fields.equals(Set.of("temp"))) fields.add("mean");
    else if (fields.equals(Set.of("inlet", "outlet"))) fields.add("dp");
    else fields.clear();
    roles = Set.copyOf(fields);
  }

  Set<String> roles() { return roles; }

  private RuntimeWindow.Reading verify(Input row, RuntimeCommit.Calculation calc, boolean trigger) {
    var reading = new RuntimeJsonCodec().read(row.reading(), RuntimeWindow.Reading.class);
    var report = reading.report();
    var position = report.position();
    var member = new Identity(row.member());
    var links = asset.content().bindings().get(member);
    require(member.equals(reading.branchId()) && links != null && row.roles().size() == links.size()
        && reading.validForMillis() == storage.validMillis() && position.partition() == storage.sourcePartition()
        && position.position() >= storage.startOffset() && position.position() < next,
        "SAMPLE_ORIGIN_MISMATCH");
    var points = new HashSet<Identity>();
    links.forEach((role, link) -> {
      require(link.stream().equals(position.stream()) && link.point().deviceId().equals(report.deviceId())
          && row.roles().containsKey(role.value()) && Double.isFinite(row.roles().get(role.value())),
          "SAMPLE_ORIGIN_MISMATCH");
      points.add(asset.content().componentRoles().get(role).pointCode());
    });
    var device = new SourceCatalog.DeviceKey(report.offset().source(), report.deviceId());
    var rule = new SamplingEvent.Rule(device, member, SamplingEvent.Policy.PER_REPORT, points);
    var original = new SamplingEvent(1, rule, List.of(report));
    var origin = RuntimeIdentities.sampling(original, calc.key().domain(), List.of());
    require(origin.triggerId().value().equals(row.event())
        && (!trigger || origin.sampleGroupId().equals(calc.sampleGroupId())), "SAMPLE_TRIGGER_MISMATCH");
    return reading;
  }

  /** 实时图按实际生效和共同有效区间解释时点结果，不作时间加权或事件窗口封窗。 */
  StageProgress.Window pin(Context base, RuntimeCommit.Calculation calc, SamplingChannel.Detail detail,
                           List<Target> attempts, Runnable authorize) {
    if (detail == null || roles.isEmpty() || !roles.contains(detail.field())) return null;
    boolean pressure = detail.field().equals("dp");
    if (!pressure && !detail.field().equals("mean")) return null;
    var output = calc.results().stream().filter(r -> r.resultKey().value().equals(detail.resultKey()))
        .findFirst().orElseThrow();
    var trigger = verify(detail.trigger(), calc, true);
    long at = output.effectiveAtMillis();
    var finalized = output.finalizedAtMillis();
    if (finalized == null || at >= finalized) return null;
    require(trigger.takenAtMillis() == finalized && trigger.report().timestampMillis() == at
        && (pressure ? detail.trigger().member() : asset.ref().groupId().value()).equals(base.objectId()),
        "SAMPLE_RESULT_MISMATCH");
    // 只回读生效时刻至接管定稿之间的共同有效区间，不外推至页面查询时间。
    var readings = detail.participants().stream().map(row -> verify(row, calc, false)).toList();
    if (readings.isEmpty() || readings.size() > storage.maxRecords()) return null;
    long end = Math.min(finalized, readings.stream().mapToLong(RuntimeWindow.Reading::expiresAtMillis).min().orElseThrow());
    if (end <= at) return null;
    var context = new Context(base.graph(), base.runId(), base.objectId(), base.sourceId(), base.nodeId(),
        base.eventId(), at, end, base.observedAtMillis());
    var samples = new ArrayList<Sample>();
    var members = new ArrayList<Contribution>();
    for (int i = 0; i < readings.size(); i++) {
      var row = detail.participants().get(i);
      var reading = readings.get(i);
      if (!reading.validAt(at) || reading.takenAtMillis() > finalized) return null;
      var report = reading.report();
      var device = report.deviceId().value();
      // 压差以单设备双角色整报产生一份派生值。限时取样另按原角色返回，不拆成两个设备。
      if (pressure) require(row.equals(detail.trigger()), "SAMPLE_ORIGIN_MISMATCH");
      double value = pressure ? detail.value() : row.roles().get("temp");
      samples.add(new Sample(row.event(), device, report.timestampMillis(), reading.firstReceivedAtMillis(),
          reading.takenAtMillis(), reading.expiresAtMillis(), value, true, pressure ? "整报压差" : "有效成员温度"));
      members.add(new Contribution(device, row.member(), row.event(), end - at, value,
          List.of(new Segment(row.event(), at, end))));
    }

    int expected = pressure ? 1 : asset.content().members().size();
    var unit = asset.content().componentRoles().get(new Identity(pressure ? "inlet" : "temp")).unit();
    var result = new Result(State.FINAL, members.size() == expected ? Completeness.AS_RECEIVED : Completeness.PARTIAL,
        detail.value(), unit, "整报生效时点", detail.resultKey(), output.revision().value());
    var original = new WorkbenchObservation(context, Branch.TIMELY, finalized, null, finalized, result, members,
        expected, samples, Commit.COMMITTED, attempts);
    var sample = new DiagnosticCapture.Sample(Long.toString(trigger.takeoverSeq()),
        new SamplingTrial.Row(source, detail.trigger().member(), at, detail.trigger().roles()));
    pinned.put(context, new Pinned(original, sample, authorize));
    return StageProgress.Window.of(original);
  }

  private Pinned get(Context context) {
    var item = pinned.get(context);
    if (item == null) throw PointRunObservations.missing();
    item.authorize().run();
    return item;
  }

  @Override public WorkbenchObservation window(Context context, Branch branch) {
    var original = get(context).original();
    if (original.branch() != branch) throw PointRunObservations.missing();
    return original;
  }

  @Override public StageObservations.Captured sample(StageProgress.Window original) {
    var item = get(original.context());
    return new StageObservations.Captured(StageProgress.Window.of(item.original()), item.sample());
  }

  @Override public Target attempt(AttemptRef ref) {
    return pinned.values().stream().flatMap(p -> p.original().targets().stream())
        .filter(t -> t.original().equals(ref)).findFirst().orElseThrow(PointRunObservations::missing);
  }
}
