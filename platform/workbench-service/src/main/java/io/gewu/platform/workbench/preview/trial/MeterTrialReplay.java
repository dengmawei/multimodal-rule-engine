package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.Action;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.contracts.RuntimeCommit.Partition;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 一次试算只持有本地帧。每个业务测点一条表底进度、两条独立截止，不申请正式接管、提交或发送。 */
final class MeterTrialReplay implements ManagedCallbacks.Host, AutoCloseable {
  private static final int SOURCE = 0, DELTA = 1, SHIFT = 2, DAY = 3;
  private record Pending(long sampled, int order, EventRecord event) {}
  private static final class Lane {
    final Identity point;
    final Map<Integer, ManagedFrame> frames = new HashMap<>();
    final Map<Integer, Long> closed = new HashMap<>();
    final Queue<Pending> queue = new PriorityQueue<>(Comparator.comparingLong(Pending::sampled)
        .thenComparingInt(Pending::order));
    Long progress;
    Lane(Identity point) { this.point = point; }
  }

  private final TrialPlan plan;
  private final ProductionCalendar calendar;
  private final List<OperatorFactory> factories;
  private final List<Operator> operators = new ArrayList<>();
  private final Map<Integer, ManagedCallbacks> callbacks = new HashMap<>();
  private final Identity run = new Identity("trial-" + UUID.randomUUID());
  private final Map<String, Lane> lanes = new TreeMap<>();
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private final List<Value> actual = new ArrayList<>();
  private final List<String> records = new ArrayList<>();
  private long clock;
  private int sequence;
  private int bytes;
  private int budget = 1024;

  MeterTrialReplay(TrialPlan plan, List<OperatorFactory> factories) {
    this.plan = plan;
    this.calendar = MeterAdmission.calendar(plan.compiled().graph());
    this.factories = List.copyOf(factories);
    plan.sources().forEach(point -> lanes.put(point.value(), new Lane(point)));
  }

  Result replay(Script script) {
    long horizon = script.expectedThrough();
    require(!script.expected().isEmpty() && horizon > calendar.startMillis() && horizon <= calendar.expiresAtMillis(),
        "TRIAL_EXPECTATION_REQUIRED");
    open();
    var trace = new ArrayList<Trace>();
    for (var step : script.steps()) {
      require(step.atMillis() >= clock, "TRIAL_CLOCK_REGRESSION");
      clock = step.atMillis();
      var kind = step.kind();
      boolean control = kind == Kind.CLOCK || kind == Kind.RESTART;
      require(control == (step.source() == null) && (kind == Kind.DATA) == (step.event() != null)
          && (kind == Kind.DATA) == (step.receivedMillis() != null)
          && (kind == Kind.PROGRESS || kind == Kind.CUTOFF) == (step.throughMillis() != null), "TRIAL_STEP_INVALID");
      Long sampled = null;
      var decision = kind.name();
      if (kind == Kind.DATA) {
        var lane = lane(step.source());
        require(step.receivedMillis() >= 0 && step.receivedMillis() <= clock, "TRIAL_EVENT_INVALID");
        var event = source(step.event(), lane);
        sampled = event.eventTime().instant().toEpochMilli();
        if (lane.progress != null && sampled < lane.progress) {
          decision = "LATE";
        } else {
          if (lane.queue.size() >= 64) throw new GraphException("TRIAL_BUFFER_LIMIT", 413);
          lane.queue.add(new Pending(sampled, sequence, event));
          decision = "BUFFERED";
        }
      } else if (kind == Kind.PROGRESS) {
        advance(lane(step.source()), step.throughMillis());
      } else if (kind == Kind.CUTOFF) {
        var parts = step.source().split(":", 2);
        require(parts.length == 2 && Set.of("shift", "day").contains(parts[0]), "TRIAL_CLOCK_MISMATCH");
        seal(lane(parts[1]), parts[0].equals("shift") ? SHIFT : DAY, step.throughMillis());
      } else if (kind == Kind.RESTART) {
        // 重建实例不改变本次接管序、每点差值前沿和两份报告的定稿前缀。
        close();
        open();
      }
      var due = lanes.values().stream().flatMap(l -> l.frames.values().stream())
          .flatMap(f -> f.timers().values().stream()).map(r -> r.action().dueMillis()).min(Long::compareTo).orElse(null);
      trace.add(new Trace(kind, clock, step.source(), step.receivedMillis(), sampled, step.throughMillis(),
          decision, lanes.values().stream().mapToInt(l -> l.queue.size()).sum(), due));
    }

    boolean waiting = lanes.values().stream().anyMatch(l -> l.progress == null || l.progress < horizon || !l.queue.isEmpty()
        || l.closed.getOrDefault(SHIFT, calendar.startMillis()) < horizon
        || l.closed.getOrDefault(DAY, calendar.startMillis()) < horizon);
    boolean mismatch = actual.size() > script.expected().size()
        || !actual.equals(script.expected().subList(0, actual.size()));
    var status = mismatch ? "FAILED" : waiting ? "WAITING" : actual.equals(script.expected()) ? "COMPLETED" : "FAILED";
    return new Result(run.value(), status, trace, script.expected(), actual, records, List.of());
  }

  private Lane lane(String key) {
    var lane = lanes.get(key);
    require(lane != null, "TRIAL_SOURCE_MISMATCH");
    return lane;
  }

  /** 只允许同一原报的表底和连续性字段。来源节点不能改写测点、时间或补造读数。 */
  private EventRecord source(String raw, Lane lane) {
    count();
    var snapshot = plan.sampleSnapshot();
    var packet = streams.parse(snapshot.stream(), 0, ++sequence, raw);
    var event = MeterSource.capture(snapshot, packet);
    require(event.entityKey().equals(new TextValue(lane.point.value())), "TRIAL_SOURCE_MISMATCH");
    events.requireContract(event, plan.chain().get(SOURCE).resolved().outputContracts().get("out"));
    var result = new ArrayList<OutputRecord>();
    operators.get(SOURCE).onEvent(new InputEvent("connector", event), (port, record) -> {
      require(result.isEmpty() && "out".equals(port), "TRIAL_SOURCE_MISMATCH");
      result.add(record);
    });
    require(result.equals(List.of(event.value())), "TRIAL_SOURCE_MISMATCH");
    return event;
  }

  /** W 只排空严格早于 W 的表底。同刻实测需全部交给差值包裁决，再消费 T+1 定时器。 */
  private void advance(Lane lane, long boundary) {
    require(boundary >= 0 && boundary <= clock && (lane.progress == null || lane.progress <= boundary),
        "TRIAL_BOUNDARY_INVALID");
    var time = new ManagedCallbacks.Observation(clock, lane.progress, boundary);
    while (!lane.queue.isEmpty() && lane.queue.peek().sampled() < boundary) {
      var item = lane.queue.remove();
      drain(lane, item.sampled(), time);
      accept(lane, DELTA, item.event(), time);
    }
    drain(lane, boundary, time);
    lane.progress = boundary;
  }

  private void drain(Lane lane, long through, ManagedCallbacks.Observation time) {
    for (var action = action(lane, DELTA); action != null && action.dueMillis() <= through; action = action(lane, DELTA)) {
      require(action.domain() == RuntimeWindow.Domain.EVENT_TIME, "TRIAL_CLOCK_MISMATCH");
      fire(lane, DELTA, action, time);
    }
  }

  /** 截止声明的是本视图周期右端。延迟和到期动作都必须来自冻结的报告节点，墙钟不能替任一分支定稿。 */
  private void seal(Lane lane, int index, long through) {
    var config = plan.chain().get(index).resolved().canonicalConfig().value().values();
    var view = ProductionCalendar.View.valueOf(((TextValue) config.get("view")).value());
    long cursor = lane.closed.getOrDefault(index, calendar.startMillis());
    var window = calendar.at(view, cursor).orElseThrow(() -> new GraphException("TRIAL_BOUNDARY_INVALID", 409));
    long delay = ((DecimalValue) config.get("delayMillis")).value().longValueExact();
    long due = Math.addExact(window.period().endMillis(), delay);
    var action = action(lane, index);
    require(through == window.period().endMillis() && clock >= due && action != null
        && action.domain() == RuntimeWindow.Domain.RUNTIME_CLOCK && action.dueMillis() == due, "TRIAL_BOUNDARY_INVALID");
    fire(lane, index, action, new ManagedCallbacks.Observation(clock, null, null));
    lane.closed.put(index, through);
  }

  private Action action(Lane lane, int index) {
    var timers = lane.frames.get(index).timers();
    require(timers.size() <= 1, "TRIAL_TIMER_UNSUPPORTED");
    return timers.isEmpty() ? null : timers.values().iterator().next().action();
  }

  private void fire(Lane lane, int index, Action action, ManagedCallbacks.Observation time) {
    count();
    lane.frames.put(index, callbacks.get(index).onTimer(lane.frames.get(index), time,
        (TimerAwareV2) operators.get(index), action, collect(lane, index)));
  }

  private void accept(Lane lane, int index, EventRecord event, ManagedCallbacks.Observation time) {
    count();
    lane.frames.put(index, callbacks.get(index).onEvent(lane.frames.get(index), time, operators.get(index),
        new InputEvent("in", event), collect(lane, index)));
  }

  private OutputCollector collect(Lane lane, int index) {
    return (port, record) -> {
      count();
      require("out".equals(port) && record.entityKey().equals(new TextValue(lane.point.value())), "TRIAL_OUTPUT_INVALID");
      var node = plan.chain().get(index).resolved();
      var event = new EventRecord(new Identity("out-" + budget), record, Map.of());
      events.requireContract(event, node.outputContracts().get(port));
      if (index == DELTA) {
        // 两支首次接管同一原件。只改派生发布时间，区间、连续性证据和业务键始终来自差值包。
        for (int branch : List.of(SHIFT, DAY)) {
          var edge = plan.compiled().graph().exchanges().get(branch - 1).edge();
          var trace = new TreeMap<String, Identity>();
          trace.put("sourceNodeId", edge.from().nodeId());
          trace.put("sourcePortId", edge.from().portId());
          var value = record;
          var id = event.eventId();
          if (record.eventTime().instant().toEpochMilli() < clock) {
            trace.put("original", id);
            id = new Identity(PlanningFingerprint.of("derived-publication-v1",
                List.of(id, edge.edgeId(), lane.point, clock)).value());
            var published = new TimestampValue(Math.floorDiv(clock, 1000), Math.floorMod(clock, 1000) * 1_000_000);
            value = new OutputRecord(record.recordKind(), record.entityKey(), published,
                record.payload(), record.quality(), record.change());
          }
          var derived = new EventRecord(id, value, trace);
          events.requireContract(derived, edge.contract());
          accept(lane, branch, derived, new ManagedCallbacks.Observation(clock, null, null));
        }
        return;
      }
      var encoded = events.encode(event);
      bytes += encoded.getBytes(UTF_8).length;
      if (records.size() >= 128 || bytes > 262144) throw new GraphException("TRIAL_OUTPUT_LIMIT", 413);
      records.add(encoded);
      if (!"periodFinal".equals(record.recordKind())) return;
      var fields = record.payload().values();
      var summary = String.join("|", ((TextValue) fields.get("view")).value(), lane.point.value(),
          Long.toString(((Int64Value) fields.get("start")).value()), Long.toString(((Int64Value) fields.get("end")).value()),
          ((TextValue) fields.get("completeness")).value(), amount(fields.get("knownQuantity")), amount(fields.get("totalQuantity")));
      actual.add(new Value(((Int64Value) fields.get("cutoff")).value(), summary));
    };
  }

  private static String amount(PublicValue value) {
    return value == NullValue.INSTANCE ? "UNAVAILABLE" : ((DecimalValue) value).value().stripTrailingZeros().toPlainString();
  }

  private void open() {
    for (int index = SOURCE; index <= DAY; index++) {
      var spec = plan.chain().get(index);
      var node = spec.resolved();
      OperatorContext context = new ConditionContext(node, run);
      if (index != SOURCE) {
        var stage = plan.compiled().graph().stages().get(index);
        var partition = new Partition(plan.compiled().space(), run, new Identity("isolated"), stage.stageId(),
            new Identity("local"));
        var callback = new ManagedCallbacks(partition, node, ScenarioTrialBundle.METER_CAPS, spec.resourceSnapshots(), this);
        callbacks.put(index, callback);
        for (var lane : lanes.values()) {
          var owner = new BusinessKey(stage.demands().partition().keyDomain(), lane.point);
          plan.compiled().partitions().partition(stage.stageId(), owner);
          lane.frames.putIfAbsent(index, callback.empty(owner));
        }
        context = callback.context();
      }
      var operator = factories.get(index).create(node, context);
      operators.add(operator);
      require((index != SOURCE) == (operator instanceof TimerAwareV2), "TRIAL_CALLBACK_MISMATCH");
      operator.open();
    }
  }

  private void count() {
    if (--budget < 0) throw new GraphException("TRIAL_CALLBACK_LIMIT", 413);
  }

  public long encodedBytes(PublicValue value, ValueType schema) {
    return (schema == null ? values.encodeTagged(value) : values.encodeCanonical(value, schema)).getBytes(UTF_8).length;
  }

  public RuntimeWindow windowFor(long time, Identity key) { throw new UnsupportedOperationException(); }
  public void diagnose(Diagnostic diagnostic) { throw new GraphException("TRIAL_METER_DIAGNOSTIC", 409); }

  @Override public void close() {
    callbacks.clear();
    if (!operators.isEmpty()) {
      try { operators.remove(operators.size() - 1).close(); }
      finally { close(); }
    }
  }
}
