package io.gewu.platform.worker.publication;

import static io.gewu.platform.worker.publication.PublicationPlan.require;
import static io.gewu.platform.worker.publication.PublicationPlan.Mode.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.LogicalPartitionPlan;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionBatch.PointUpdate;
import io.gewu.platform.worker.host.ManagedTimeHost.Emission;
import io.gewu.platform.worker.publication.PublicationPanel.*;
import io.gewu.platform.worker.publication.PublicationPolicy.Sample;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 同一分区、业务键和源端口的有序发布。宿主先按原位置去重，按序提供追加结果或完整窗口修订。
 * 候选与输入位置、点更新和原文一起交给提交者。未知时冻结原批，不能安装候选或再次读最新值生成请求。
 */
public final class ManagedPublication {
  public record Window(Identity resultId, long revision, long start, long end, long asOf, String stage) {
    boolean complete() { return "FINAL".equals(stage); }

    static Window read(EventRecord event) {
      var fields = event.payload().values();
      var change = (RecordChange.Upsert) event.change();
      var window = new Window(change.resultKey(), ((Int64Value) fields.get("revision")).value(),
          ((Int64Value) fields.get("start")).value(), ((Int64Value) fields.get("end")).value(),
          ((Int64Value) fields.get("asOf")).value(), ((TextValue) fields.get("stage")).value());
      require(window.revision > 0 && change.revision().value().equals(Long.toString(window.revision))
          && window.start < window.end && window.start <= window.asOf && window.asOf <= window.end
          && window.stage.equals(window.asOf == window.end ? "FINAL" : "UPDATE")
          && event.eventTime().instant().equals(java.time.Instant.ofEpochMilli(window.asOf)), "OUTPUT_WINDOW_INVALID");
      return window;
    }

    void follow(Window previous) {
      if (resultId.equals(previous.resultId)) {
        require(start == previous.start && end == previous.end && !previous.complete()
            && revision > previous.revision && asOf >= previous.asOf, "OUTPUT_REVISION_REGRESSION");
      } else {
        require(previous.complete() && start >= previous.end, "OUTPUT_WINDOW_REGRESSION");
      }
    }
  }

  public record Seen(Identity event, PackageDigest digest, Window window) {}
  public record Cursor(PackageDigest scope, long lastTick, PackageDigest compared,
                       Sample latest, boolean valid, boolean fresh) {}
  public record Snapshot(Partition partition, long clock, Seen seen, Map<String, Cursor> targets) {
    public Snapshot { targets = Collections.unmodifiableMap(new TreeMap<>(targets)); }
    public byte[] bytes() {
      var bytes = WorkerPreparationCodec.write(this).getBytes(UTF_8);
      require(bytes.length <= WorkerPreparationCodec.MAX_BYTES, "OUTPUT_STATE_LIMIT");
      return bytes;
    }
  }

  /** 交付端以 payloadRef 读取不可变原文，点更新只走点流。无新增责任时也要保存变化后的游标。 */
  public record Candidate(Snapshot state, List<Calculation> calculations, Map<Identity, String> payloads,
                          List<PointUpdate> points) {
    public Candidate {
      calculations = List.copyOf(calculations);
      payloads = Map.copyOf(payloads);
      points = List.copyOf(points);
    }

    /** 每次候选对应一次计算。合批者按实际计算下标登记，原更新随摘要保管至点分区确认。 */
    public List<Handoff> handoffs(LogicalPartitionPlan plan, List<Calculation> batch, int index, Identity stage) {
      if (points.isEmpty()) return List.of();
      require(batch.get(index).equals(calculations.get(0)), "POINT_HANDOFF_MISMATCH");
      return points.stream().map(point -> {
        var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(point).getBytes(UTF_8));
        var route = plan.handoff(state.partition(), batch, index, stage, digest);
        require(route.destinationKey().equals(batch.get(index).key()), "POINT_HANDOFF_MISMATCH");
        return route;
      }).toList();
    }
  }

  /** 只有原批已提交才向点分区投递。路由、原位置与正文一并入日志，由 PointStream 再核写权和事件身份。 */
  public static PartitionBatch.Step pointStep(RuntimeCommit frame, Lookup proof, int ordinal,
                                              PointUpdate update, PartitionCommit.Partition destination,
                                              long position) {
    var codec = new RuntimeJsonCodec();
    var transfer = codec.transfer(frame, proof, ordinal);
    var route = transfer.route();
    var source = transfer.upstream().partition();
    require(source.spaceId().equals(destination.spaceId()) && source.runScope().equals(destination.runScope())
        && source.version().equals(destination.version()) && destination.stageId().equals(route.destinationStage())
        && destination.partitionId().equals(route.destinationPartition())
        && route.destinationKey().equals(transfer.originalKey())
        && route.payloadDigest().equals(PackageDigest.ofBytes(WorkerPreparationCodec.write(update).getBytes(UTF_8))),
        "POINT_HANDOFF_MISMATCH");

    var bytes = codec.write(transfer).getBytes(UTF_8);
    var trigger = new ResultDelivery.Trigger(source.stageId(), 0, frame.commitSeq(),
        new Identity(PackageDigest.ofBytes(bytes).value()), route.destinationKey().value());
    return new PartitionBatch.Step(position, PartitionBatch.Kind.INPUT, trigger, PartitionUpdate.encode(bytes),
        List.of(), List.of(update), List.of(), List.of());
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final PublicationPanel panel;

  public ManagedPublication(PublicationPanel panel) { this.panel = Objects.requireNonNull(panel); }

  public Snapshot initial() {
    var targets = new TreeMap<String, Cursor>();
    panel.lanes.forEach((name, lane) -> targets.put(name, empty(lane)));
    return new Snapshot(panel.partition, -1, null, targets);
  }

  private static Cursor empty(Lane lane) { return new Cursor(lane.scope(), -1, null, null, false, false); }

  public Snapshot restore(byte[] bytes) {
    var state = WorkerPreparationCodec.read(bytes, Snapshot.class);
    check(state, Math.max(state.clock(), 0));
    for (var entry : state.targets().entrySet()) {
      var latest = entry.getValue().latest();
      if (latest != null) new PublicValueJsonCodec().decodeStored(latest.fields(), panel.lanes.get(entry.getKey()).shape());
    }
    require(Arrays.equals(bytes, state.bytes()), "OUTPUT_STATE_MISMATCH");
    return state;
  }

  private void check(Snapshot state, long clock) {
    require(clock >= 0 && state.clock() >= -1 && clock >= state.clock(), "OUTPUT_CLOCK_REGRESSION");
    require(panel.partition.equals(state.partition()) && panel.lanes.keySet().equals(state.targets().keySet())
        && (state.seen() == null || panel.revisions == (state.seen().window() != null)), "OUTPUT_STATE_MISMATCH");
    panel.lanes.forEach((name, lane) -> {
      var cursor = state.targets().get(name);
      var config = lane.config();
      require(lane.scope().equals(cursor.scope()) && cursor.lastTick() >= -1 && cursor.lastTick() <= state.clock()
          && (cursor.lastTick() == -1 || config.mode() == PERIODIC && cursor.lastTick() % config.periodMillis() == 0)
          && (cursor.latest() != null) == (cursor.valid() && config.mode() == PERIODIC)
          && (cursor.compared() != null) == (cursor.valid() && config.mode() == ON_CHANGE)
          && (!cursor.valid() || state.seen() != null) && (!cursor.fresh() || cursor.latest() != null),
          "OUTPUT_STATE_MISMATCH");
      require(cursor.lastTick() < 0 || clock - cursor.lastTick() <= config.periodMillis(), "OUTPUT_TIMER_GAP");
    });
  }

  /** 首次按冻结的对齐时刻 tick 激活周期，后续动作随工作集入检查点，无输入也须恢复。 */
  public List<Action> pendingActions(Snapshot state) {
    check(state, Math.max(0, state.clock()));
    var actions = new ArrayList<Action>();
    panel.lanes.forEach((name, lane) -> {
      long last = state.targets().get(name).lastTick();
      if (last < 0) return;
      long period = lane.config().periodMillis();
      actions.add(new Action(lane.id(), panel.key, new Identity("publication-clock"),
          RuntimeWindow.Domain.RUNTIME_CLOCK, Math.addExact(last, period), Math.incrementExact(last / period)));
    });
    return List.copyOf(actions);
  }

  /** 仅在已批准的同源计划换版边界使用。旧交付责任仍由旧日志持有，绝不复制到新绑定。 */
  public Snapshot transfer(ManagedPublication previous, Snapshot committed) {
    previous.check(committed, Math.max(0, committed.clock()));
    var old = previous.panel;
    var a = old.partition;
    var b = panel.partition;
    require(a.spaceId().equals(b.spaceId()) && a.runScope().equals(b.runScope()) && a.stageId().equals(b.stageId())
        && a.partitionId().equals(b.partitionId()) && old.key.equals(panel.key) && old.source.equals(panel.source),
        "OUTPUT_SOURCE_MISMATCH");
    var targets = new TreeMap<String, Cursor>();
    panel.lanes.forEach((name, lane) -> {
      var prior = committed.targets().get(name);
      targets.put(name, prior != null && lane.scope().equals(prior.scope()) ? prior : empty(lane));
    });
    return new Snapshot(b, committed.clock(), committed.seen(), targets);
  }

  /** ordinal 为同一触发同一端口内的原序号，不随合批或目标顺序改变。 */
  public Candidate accept(Snapshot before, Emission emission, int ordinal, long clock) {
    var owner = emission.owner();
    var p = panel.partition;
    require(ordinal >= 0 && owner.spaceId().equals(p.spaceId()) && owner.runScope().equals(p.runScope())
        && owner.stageId().equals(p.stageId()) && owner.key().equals(panel.key)
        && owner.nodeId().equals(panel.source.upstreamNodeId()) && emission.port().equals(panel.port.value()),
        "OUTPUT_SOURCE_MISMATCH");
    var id = new Identity(PlanningFingerprint.of("publication-event-v1",
        List.of(emission.trigger(), owner.nodeId(), panel.port, ordinal)).value());
    var event = new EventRecord(id, emission.value(), Map.of());
    check(before, clock);
    require(event.entityKey().equals(new TextValue(panel.key.value().value())), "OUTPUT_RESULT_MISMATCH");
    new EventRecordJsonCodec().requireContract(event, panel.source.contract());

    var window = panel.revisions ? Window.read(event) : null;
    var seen = new Seen(id, PlanningFingerprint.of("publication-content-v1", emission.value()), window);
    var prior = before.seen();
    if (prior != null) {
      if (prior.event().equals(id) || window != null && window.resultId().equals(prior.window().resultId())
          && window.revision() == prior.window().revision()) {
        require(prior.digest().equals(seen.digest()), "OUTPUT_INPUT_CONFLICT");
        return unchanged(before);
      }
      if (window != null) window.follow(prior.window());
    }

    long at = event.eventTime().instant().toEpochMilli();
    var source = result(window == null ? id : window.resultId(), window == null ? 1 : window.revision(),
        at, window == null || window.complete() ? clock : null, List.of());
    var output = RuntimeIdentities.outputId(panel.partition, panel.key, source);
    var targets = new ArrayList<Target>();
    var payloads = new HashMap<Identity, String>();
    var points = new ArrayList<PointUpdate>();
    var next = new TreeMap<String, Cursor>();
    for (var entry : panel.lanes.entrySet()) {
      var lane = entry.getValue();
      var config = lane.config();
      var cursor = before.targets().get(entry.getKey());
      var fields = new TreeMap<String, PublicValue>();
      config.fields().forEach((name, from) -> fields.put(name, event.payload().values().get(from)));
      boolean waiting = window != null && !window.complete() && config.stage() == Stage.FINAL_ONLY;
      boolean invalid = fields.containsValue(NullValue.INSTANCE) || event.quality().flags().contains("UNAVAILABLE");
      if (waiting || invalid) {
        // 没有本期数值时撤销旧缓存。点只在有效转失效时登记一次，不补零也不重复触发。
        if (lane.point() != null && cursor.valid())
          points.add(point(lane, new Sample(output, event.eventTime(), null, Map.of()), "INVALIDATED"));
        next.put(entry.getKey(), new Cursor(lane.scope(), cursor.lastTick(), null, null, false, false));
        continue;
      }

      var sample = new Sample(output, event.eventTime(), new PublicValueJsonCodec().encodeCanonical(
          new ObjectValue(fields), lane.shape()), PublicationPlan.originalTimes(event, config.fields()));
      PackageDigest compared = null;
      if (config.mode() == ON_CHANGE) {
        var selected = new TreeMap<String, PublicValue>();
        config.compare().forEach(name -> selected.put(name, fields.get(name)));
        compared = PlanningFingerprint.of("publication-compare-v1", new ObjectValue(selected));
      }
      // 周期与变化只筛选过程快照。定稿不能被下一窗覆盖，也不能被同刻的周期动作再发一次。
      boolean settled = window != null && window.complete();
      boolean periodic = config.mode() == PERIODIC;
      if (periodic && settled) {
        next.put(entry.getKey(), new Cursor(lane.scope(), cursor.lastTick(), null, null, false, false));
      } else {
        next.put(entry.getKey(), new Cursor(lane.scope(), cursor.lastTick(), compared, periodic ? sample : null,
            true, periodic));
      }
      boolean sameWindow = window == null || prior != null && window.resultId().equals(prior.window().resultId());
      if (!settled && (periodic || sameWindow && compared != null && compared.equals(cursor.compared())))
        continue;
      if (lane.point() != null) points.add(point(lane, sample, "VALUE"));
      else targets.add(external(lane, sample, window, null, payloads));
    }

    var published = new Result(source.nodeId(), source.portId(), source.resultKey(), source.revision(),
        at, source.finalizedAtMillis(), targets);
    return new Candidate(new Snapshot(panel.partition, clock, seen, next),
        List.of(new Calculation(panel.key, null, emission.trigger(), List.of(published))), payloads, points);
  }

  private static Candidate unchanged(Snapshot before) {
    return new Candidate(before, List.of(), Map.of(), List.of());
  }

  private Result result(Identity key, long revision, long at, Long finalized, List<Target> targets) {
    return new Result(panel.source.upstreamNodeId(), panel.port, key, new Revision(Long.toString(revision)),
        at, finalized, targets);
  }

  /** 按计划时刻登记独立责任。正文保留原输出身份和原时间，查证不重新取缓存。 */
  public Candidate tick(Snapshot before, Identity target, long plannedAt) {
    var lane = panel.lanes.get(target.value());
    require(lane != null && lane.config().mode() == PERIODIC && plannedAt >= 0
        && plannedAt % lane.config().periodMillis() == 0, "OUTPUT_TIMER_MISMATCH");
    check(before, Math.max(before.clock(), plannedAt));
    var cursor = before.targets().get(target.value());
    if (cursor.lastTick() == plannedAt) return unchanged(before);
    require(plannedAt >= before.clock() && (cursor.lastTick() < 0
        || plannedAt - cursor.lastTick() == lane.config().periodMillis()), "OUTPUT_TIMER_GAP");

    var next = new TreeMap<>(before.targets());
    next.put(target.value(), new Cursor(lane.scope(), plannedAt, null, cursor.latest(), cursor.valid(), false));
    var state = new Snapshot(panel.partition, plannedAt, before.seen(), next);
    if (!cursor.valid() || !cursor.fresh() && !lane.config().repeat()) return unchanged(state);

    var payloads = new HashMap<Identity, String>();
    var due = new Identity(PlanningFingerprint.of("publication-tick-v1", List.of(lane.id(), plannedAt)).value());
    var responsibility = external(lane, cursor.latest(), before.seen().window(), plannedAt, payloads);
    var result = result(due, 1, plannedAt, plannedAt, List.of(responsibility));
    return new Candidate(state, List.of(new Calculation(panel.key, null, due, List.of(result))), payloads, List.of());
  }

  private PointUpdate point(Lane lane, Sample sample, String kind) {
    var body = PublicationPolicy.body(sample, null, panel.key.value(), lane.units(), true);
    var target = new ResultDelivery.Target(lane.config().target(), lane.config().revision());
    return PublicationPolicy.point(body, kind, sample.outputId(), lane.id(), target);
  }

  private Target external(Lane lane, Sample sample, Window window, Long plannedAt, Map<Identity, String> bytes) {
    var body = PublicationPolicy.body(sample, plannedAt, panel.key.value(), lane.units(), false);
    if (window != null) {
      var value = (ObjectNode) JSON.readTree(body);
      value.set("window", JSON.valueToTree(window));
      body = JSON.writeValueAsBytes(value);
    }
    var digest = PackageDigest.ofBytes(body);
    var ref = new Identity(digest.value());
    bytes.put(ref, new String(body, UTF_8));
    return new Target(lane.config().target(), lane.config().revision(), ref, digest);
  }
}
