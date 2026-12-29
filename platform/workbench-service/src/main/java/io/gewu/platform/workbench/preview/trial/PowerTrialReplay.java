package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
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

/** 两个原包只持有本次试算的帧和内存收集器。HTTP 终点仍在原计划中，不实例化交付、提交或实际输入通道。 */
final class PowerTrialReplay implements ManagedCallbacks.Host, AutoCloseable {
  private record Pending(long sampled, int order, EventRecord event) {}
  private static final class Lane {
    final Identity member;
    final Queue<Pending> queue = new PriorityQueue<>(Comparator.comparingLong(Pending::sampled)
        .thenComparingInt(Pending::order));
    ManagedFrame frame;
    Long through;

    Lane(Identity member) { this.member = member; }
  }

  private final Identity run = new Identity("trial-" + UUID.randomUUID());
  private final TrialPlan plan;
  private final PowerSource source;
  private final Identity point;
  private final List<OperatorFactory> factories;
  private final Map<String, Lane> lanes = new TreeMap<>();
  private final List<Value> actual = new ArrayList<>();
  private final List<String> records = new ArrayList<>();
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private ManagedCallbacks callbacks;
  private Operator reading, integral;
  private long clock;
  private int sequence, bytes;
  private int budget = 1024;

  PowerTrialReplay(TrialPlan plan, List<OperatorFactory> factories) {
    this.plan = plan;
    this.factories = List.copyOf(factories);
    source = PowerSource.restore(plan.compiled().graph(), plan.binding());
    var snapshot = (MultiRoleSnapshot) plan.binding();
    point = snapshot.content().componentRoles().get(new Identity("power")).pointCode();
    plan.sources().forEach(id -> lanes.put(id.value(), new Lane(id)));
  }

  Result replay(Script script) {
    long horizon = script.expectedThrough();
    require(horizon > 0 && horizon % 60000 == 0 && !script.expected().isEmpty(), "TRIAL_EXPECTATION_REQUIRED");
    open();
    var trace = new ArrayList<Trace>();
    for (var step : script.steps()) {
      require(step.atMillis() >= clock, "TRIAL_CLOCK_REGRESSION");
      clock = step.atMillis();
      var kind = step.kind();
      boolean data = kind == Kind.DATA, progress = kind == Kind.PROGRESS;
      require(kind != null && kind != Kind.CUTOFF && (data || progress) == (step.source() != null)
          && data == (step.event() != null) && data == (step.receivedMillis() != null)
          && progress == (step.throughMillis() != null), "TRIAL_STEP_INVALID");
      var lane = step.source() == null ? null : lanes.get(step.source());
      require(!(data || progress) || lane != null, "TRIAL_SOURCE_MISMATCH");
      Long sampled = null;
      String decision = kind.name();
      if (data) {
        require(step.receivedMillis() >= 0 && step.receivedMillis() <= clock, "TRIAL_EVENT_INVALID");
        var event = capture(lane, step.event());
        sampled = event.eventTime().instant().toEpochMilli();
        require(sampled >= 0, "TRIAL_EVENT_INVALID");
        if (lane.through != null && sampled < lane.through) decision = "LATE";
        else {
          if (lane.queue.size() >= 64) throw new GraphException("TRIAL_BUFFER_LIMIT", 413);
          lane.queue.add(new Pending(sampled, sequence, event));
          decision = "BUFFERED";
        }
      } else if (progress) advance(lane, step.throughMillis());
      else if (kind == Kind.RESTART) {
        // 重建算子而保留本轮每台设备的有序输入、有效期与未消费动作。
        close();
        open();
      }
      var next = lanes.values().stream().flatMap(l -> l.frame.timers().values().stream())
          .map(t -> t.action().dueMillis()).min(Long::compareTo).orElse(null);
      trace.add(new Trace(kind, clock, step.source(), step.receivedMillis(), sampled, step.throughMillis(),
          decision, lanes.values().stream().mapToInt(l -> l.queue.size()).sum(), next));
    }

    boolean waiting = lanes.values().stream().anyMatch(l -> l.through == null || l.through < horizon || !l.queue.isEmpty());
    boolean mismatch = actual.size() > script.expected().size() || !script.expected().subList(0, actual.size()).equals(actual);
    var status = mismatch ? "FAILED" : waiting ? "WAITING" : actual.equals(script.expected()) ? "COMPLETED" : "FAILED";
    return new Result(run.value(), status, trace, script.expected(), actual, records, List.of());
  }

  /** 从同一四点原报恢复功率、设备与质量。物理点码、成员键或实测声明不能由步骤替换。 */
  private EventRecord capture(Lane lane, String raw) {
    count();
    var packet = streams.parse(source.stream(), 0, ++sequence, raw);
    require(packet.size() == 4, "TRIAL_SOURCE_MISMATCH");
    var first = packet.get(0);
    var snapshot = (MultiRoleSnapshot) plan.binding();
    var device = snapshot.content().bindings().get(lane.member).get(new Identity("power")).point().deviceId();
    require(device.equals(first.deviceId()), "TRIAL_SOURCE_MISMATCH");
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(source.stream().ref()), device),
        lane.member, SamplingEvent.Policy.PER_REPORT, Set.of(point));
    var codes = new HashSet<Identity>();
    packet.forEach(row -> codes.add(row.field().pointCode()));
    var payload = raw.getBytes(UTF_8);
    var report = new SamplingEvent.Report(first.source(), device, first.timestampMillis(), codes, PackageDigest.ofBytes(payload));
    var event = source.capture(new SamplingEvent(1, rule, List.of(report)), payload);
    events.requireContract(event, plan.compiled().graph().exchanges().get(0).edge().contract());
    var forwarded = new ArrayList<OutputRecord>();
    reading.onEvent(new InputEvent("connector", event), (port, output) -> {
      require(forwarded.isEmpty() && "out".equals(port), "TRIAL_SOURCE_MISMATCH");
      forwarded.add(output);
    });
    require(forwarded.equals(List.of(event.value())), "TRIAL_SOURCE_MISMATCH");
    return event;
  }

  /** 每个成员只排空严格早于自身进度的原报。先消费同刻到期动作，再接纳相邻窗口的首笔数据。 */
  private void advance(Lane lane, long through) {
    require(through >= 0 && through <= clock && (lane.through == null || through > lane.through),
        "TRIAL_BOUNDARY_INVALID");
    var time = new ManagedCallbacks.Observation(clock, lane.through, through);
    while (!lane.queue.isEmpty() && lane.queue.peek().sampled() < through) {
      var pending = lane.queue.remove();
      drain(lane, pending.sampled(), time);
      count();
      lane.frame = callbacks.onEvent(lane.frame, time, integral, new InputEvent("in", pending.event()), collect(lane));
    }
    drain(lane, through, time);
    lane.through = through;
  }

  private void drain(Lane lane, long through, ManagedCallbacks.Observation time) {
    while (!lane.frame.timers().isEmpty()) {
      require(lane.frame.timers().size() == 1, "TRIAL_TIMER_UNSUPPORTED");
      var action = lane.frame.timers().values().iterator().next().action();
      require(action.domain() == RuntimeWindow.Domain.EVENT_TIME, "TRIAL_CLOCK_MISMATCH");
      if (action.dueMillis() > through) return;
      count();
      lane.frame = callbacks.onTimer(lane.frame, time, (TimerAwareV2) integral, action, collect(lane));
    }
  }

  private OutputCollector collect(Lane lane) {
    return (port, record) -> {
      count();
      require("out".equals(port) && record.entityKey().equals(new TextValue(lane.member.value())), "TRIAL_OUTPUT_INVALID");
      var event = new EventRecord(new Identity("out-" + budget), record, Map.of());
      events.requireContract(event, plan.chain().get(1).resolved().outputContracts().get(port));
      var encoded = events.encode(event);
      bytes += encoded.getBytes(UTF_8).length;
      if (records.size() >= 128 || bytes > 262144) throw new GraphException("TRIAL_OUTPUT_LIMIT", 413);
      records.add(encoded);

      var fields = record.payload().values();
      long end = ((TimestampValue) fields.get("end")).instant().toEpochMilli();
      require(record.quality().flags().size() == 1, "TRIAL_OUTPUT_INVALID");
      var summary = String.join("|", lane.member.value(),
          Long.toString(((TimestampValue) fields.get("start")).instant().toEpochMilli()), Long.toString(end),
          record.quality().flags().iterator().next(), Long.toString(((Int64Value) fields.get("coveredMillis")).value()),
          Long.toString(((Int64Value) fields.get("missingMillis")).value()), amount(fields.get("confirmed")),
          amount(fields.get("full")), fields.get("reason") instanceof TextValue reason ? reason.value() : "NONE");
      actual.add(new Value(end, summary));
    };
  }

  private static String amount(PublicValue value) {
    return value == NullValue.INSTANCE ? "UNAVAILABLE" : ((DecimalValue) value).value().stripTrailingZeros().toPlainString();
  }

  private void open() {
    var spec = plan.chain().get(1);
    var stage = plan.compiled().graph().stages().get(1);
    var partition = new Partition(plan.compiled().space(), run, new Identity("isolated"), stage.stageId(), new Identity("local"));
    callbacks = new ManagedCallbacks(partition, spec.resolved(), TrialPlan.CAPS, spec.resourceSnapshots(), this);
    for (var lane : lanes.values()) {
      var owner = new BusinessKey(stage.demands().partition().keyDomain(), lane.member);
      plan.compiled().partitions().partition(stage.stageId(), owner);
      if (lane.frame == null) lane.frame = callbacks.empty(owner);
    }

    var node = plan.chain().get(0).resolved();
    reading = factories.get(0).create(node, new ConditionContext(node, run));
    reading.open();
    integral = factories.get(1).create(spec.resolved(), callbacks.context());
    require(integral instanceof TimerAwareV2, "TRIAL_CALLBACK_MISMATCH");
    integral.open();
  }

  private void count() {
    if (--budget < 0) throw new GraphException("TRIAL_CALLBACK_LIMIT", 413);
  }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    return (schema == null ? values.encodeTagged(value) : values.encodeCanonical(value, schema)).getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long time, Identity key) { throw new UnsupportedOperationException(); }
  @Override public void diagnose(Diagnostic diagnostic) { throw new GraphException("TRIAL_POWER_DIAGNOSTIC", 409); }

  @Override public void close() {
    try { if (integral != null) integral.close(); }
    finally {
      integral = null;
      try { if (reading != null) reading.close(); }
      finally { reading = null; }
    }
  }
}
