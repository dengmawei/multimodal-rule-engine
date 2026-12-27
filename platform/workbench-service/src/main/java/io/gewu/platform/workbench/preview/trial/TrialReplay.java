package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 一次调用独占所有帧、重排区和模拟输出。没有正式入口、提交器、写点或发送能力。 */
public final class TrialReplay implements ManagedCallbacks.Host, AutoCloseable {
  public enum Kind { DATA, CLOCK, PROGRESS, CUTOFF, RESTART }
  public record Step(Kind kind, long atMillis, String source, Long receivedMillis, Long throughMillis, String event) {}
  public record Value(long atMillis, String value) {}
  public record Script(String sampleVersion, String clockScriptId, String expectationId,
                       List<Step> steps, long expectedThrough, List<Value> expected) {
    public Script {
      steps = List.copyOf(steps);
      expected = List.copyOf(expected);
      if (steps.isEmpty() || steps.size() > 256 || expected.size() > 128)
        throw new GraphException("TRIAL_INPUT_LIMIT", 413);
    }
  }
  public record Trace(Kind kind, long atMillis, String source, Long receivedMillis, Long sampledMillis,
                      Long throughMillis, String decision, int pending, Long nextDue) {}
  public record Result(String namespace, String status, List<Trace> trace, List<Value> expected,
                       List<Value> actual, List<String> records, List<String> diagnostics) {}
  private record Pending(long time, int sequence, EventRecord event) {}
  private static final class Lane {
    final PriorityQueue<Pending> queue = new PriorityQueue<>(Comparator.comparingLong(Pending::time)
        .thenComparingInt(Pending::sequence));
    Long through;
    ManagedFrame frame;
  }

  private final TrialPlan plan;
  private final Identity run = new Identity("trial-" + UUID.randomUUID());
  private final Map<String, Lane> lanes = new TreeMap<>();
  private final List<OperatorFactory> factories;
  private final List<Operator> operators = new ArrayList<>();
  private final List<ManagedCallbacks> callbacks = new ArrayList<>();
  private final List<Value> actual = new ArrayList<>();
  private final List<String> records = new ArrayList<>();
  private final List<String> diagnostics = new ArrayList<>();
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private ManagedFrame group;
  private long clock;
  private int budget = 1024;
  private int bytes;
  private int sequence;

  TrialReplay(TrialPlan plan, List<OperatorFactory> factories) {
    this.plan = plan;
    this.factories = List.copyOf(factories);
    plan.sources().forEach(key -> lanes.put(key.value(), new Lane()));
  }

  /** 同一脚本只运行一次。失败时调用者关闭全部算子并放弃候选，不能返回已截断的成功报告。 */
  Result replay(Script script) {
    open();
    var trace = new ArrayList<Trace>();
    var seen = new HashSet<Identity>();
    for (var step : script.steps()) {
      require(step.atMillis() >= clock, "TRIAL_CLOCK_REGRESSION");
      clock = step.atMillis();
      var lane = lanes.get(step.source() == null ? "" : step.source());
      var decision = step.kind().name();
      Long sampled = null;
      boolean control = step.kind() == Kind.CLOCK || step.kind() == Kind.RESTART;
      require(control ? step.source() == null : lane != null, "TRIAL_SOURCE_MISMATCH");
      require((step.kind() == Kind.DATA) == (step.event() != null)
          && (step.kind() == Kind.DATA) == (step.receivedMillis() != null)
          && (control || step.kind() == Kind.DATA) == (step.throughMillis() == null), "TRIAL_STEP_INVALID");

      switch (step.kind()) {
        case DATA -> {
          var event = events.decode(step.event());
          events.requireContract(event, plan.chain().get(0).resolved().outputContracts().get("out"));
          sampled = event.eventTime().instant().toEpochMilli();
          require(step.receivedMillis() <= clock && event.entityKey().equals(new TextValue(step.source()))
              && seen.add(event.eventId()), "TRIAL_EVENT_INVALID");
          if (lane.through != null && sampled < lane.through) {
            decision = "LATE";
          } else {
            if (lane.queue.size() >= 64) throw new GraphException("TRIAL_BUFFER_LIMIT", 413);
            lane.queue.add(new Pending(sampled, ++sequence, event));
            decision = "BUFFERED";
          }
        }
        case CUTOFF, PROGRESS -> {
          require(plan.strict() == (step.kind() == Kind.PROGRESS), "TRIAL_CLOCK_MISMATCH");
          long boundary = step.throughMillis();
          require(boundary <= clock && (lane.through == null || boundary >= lane.through), "TRIAL_BOUNDARY_INVALID");
          advance(lane, new Identity(step.source()), boundary);
        }
        case RESTART -> {
          // 状态、动作代次、进度和未排空输入属于会话。重开实例不清空它们，也不借墙钟推进。
          close();
          open();
        }
        case CLOCK -> { /* 有序分支只认实际接管的截止或进度。 */ }
      }
      var due = lanes.values().stream().map(TrialReplay::timer).filter(Objects::nonNull)
          .map(Action::dueMillis).min(Long::compareTo).orElse(null);
      trace.add(new Trace(step.kind(), clock, step.source(), step.receivedMillis(), sampled, step.throughMillis(),
          decision, lanes.values().stream().mapToInt(l -> l.queue.size()).sum(), due));
    }

    boolean waiting = lanes.values().stream().anyMatch(l -> l.through == null || l.through < script.expectedThrough()
        || !l.queue.isEmpty());
    boolean mismatch = actual.size() > script.expected().size()
        || !actual.equals(script.expected().subList(0, actual.size()));
    var status = mismatch ? "FAILED" : waiting ? "WAITING" : actual.equals(script.expected()) ? "COMPLETED" : "FAILED";
    return new Result(run.value(), status, trace, script.expected(), actual, records, diagnostics);
  }

  /** 与有序 Worker 一致，W 只排空严格早于 W 的读数。区间结算先于同刻接替，每次重新取最早动作。 */
  private void advance(Lane lane, Identity source, long boundary) {
    var time = new ManagedCallbacks.Observation(clock, plan.strict() ? lane.through : null, plan.strict() ? boundary : null);
    int managed = plan.window() ? 0 : 1;
    while (!lane.queue.isEmpty() && lane.queue.peek().time() < boundary) {
      var next = lane.queue.remove();
      drain(lane, next.time(), time);
      if (lane.frame == null) lane.frame = empty(managed, source);
      var event = next.event();
      count();
      if (!plan.window()) {
        var conditions = new ArrayList<EventRecord>();
        operators.get(0).onEvent(new InputEvent("in", event),
            (port, record) -> conditions.add(output(0, port, record, next.event().eventId())));
        require(conditions.size() == 1, "TRIAL_CONDITION_INVALID");
        event = conditions.get(0);
      }
      lane.frame = callbacks.get(managed).onEvent(lane.frame, time, operators.get(managed),
          new InputEvent("in", event), collect(managed, time));
    }
    drain(lane, boundary, time);
    lane.through = boundary;
  }

  private static Action timer(Lane lane) {
    if (lane.frame == null || lane.frame.timers().isEmpty()) return null;
    require(lane.frame.timers().size() == 1, "TRIAL_TIMER_UNSUPPORTED");
    return lane.frame.timers().values().iterator().next().action();
  }

  private void drain(Lane lane, long through, ManagedCallbacks.Observation time) {
    int index = plan.window() ? 0 : 1;
    for (var action = timer(lane); action != null && action.dueMillis() <= through; action = timer(lane)) {
      count();
      lane.frame = callbacks.get(index).onTimer(lane.frame, time, (TimerAwareV2) operators.get(index),
          action, collect(index, time));
      var following = timer(lane);
      require(following == null || following.dueMillis() > action.dueMillis(), "TRIAL_TIMER_LOOP");
    }
  }

  private ManagedFrame empty(int index, Identity key) {
    var stage = plan.compiled().graph().stages().get(index + 1);
    var owner = new BusinessKey(stage.demands().partition().keyDomain(), key);
    plan.compiled().partitions().partition(stage.stageId(), owner);
    return callbacks.get(index).empty(owner);
  }

  private EventRecord output(int index, String port, OutputRecord value, Identity id) {
    require("out".equals(port), "TRIAL_OUTPUT_INVALID");
    var event = new EventRecord(id, value, Map.of());
    events.requireContract(event, plan.chain().get(index + 1).resolved().outputContracts().get(port));
    return event;
  }

  private OutputCollector collect(int index, ManagedCallbacks.Observation time) {
    return (port, record) -> {
      count();
      var event = output(index, port, record, new Identity("out-" + budget));
      var encoded = events.encode(event);
      bytes += encoded.getBytes(UTF_8).length;
      if (records.size() >= 128 || bytes > 262144) throw new GraphException("TRIAL_OUTPUT_LIMIT", 413);
      records.add(encoded);
      if (index == 0) {
        if (group == null) group = empty(1, plan.group());
        group = callbacks.get(1).onEvent(group, time, operators.get(1), new InputEvent("in", event), collect(1, time));
        require(group.timers().isEmpty(), "TRIAL_TIMER_UNSUPPORTED");
        return;
      }

      var fields = record.payload().values();
      var value = fields.get(plan.window() ? "mean" : "transition");
      String result = value == NullValue.INSTANCE ? "UNAVAILABLE" : value instanceof DecimalValue d
          ? d.value().stripTrailingZeros().toPlainString() : ((TextValue) value).value();
      actual.add(new Value(record.eventTime().instant().toEpochMilli(), result));
    };
  }

  private void count() {
    if (--budget < 0) throw new GraphException("TRIAL_CALLBACK_LIMIT", 413);
  }

  private void open() {
    for (int i = 0; i < 2; i++) {
      var spec = plan.chain().get(i + 1);
      var node = spec.resolved();
      var stage = plan.compiled().graph().stages().get(i + 1).stageId();
      var partition = new Partition(plan.compiled().space(), run, new Identity("isolated"), stage, new Identity("local"));
      var callback = ManagedProfile.requested(node)
          ? new ManagedCallbacks(partition, node, TrialPlan.CAPS, spec.resourceSnapshots(), this) : null;
      callbacks.add(callback);
      var context = callback == null ? new ConditionContext(node, run) : callback.context();
      var operator = factories.get(i).create(node, context);
      operators.add(operator);
      require((callback != null) == (operator instanceof TimerAwareV2), "TRIAL_CALLBACK_MISMATCH");
      operator.open();
    }
  }

  /** 无状态具名判断没有状态、时间和异步访问权。 */
  private record ConditionContext(ResolvedNode node, Identity runScope) implements OperatorContext {
    public Identity nodeId() { return node.nodeId(); }
    public PackageDigest packageDigest() { return node.packageDigest(); }
    public ConfigView config() { return node.canonicalConfig(); }
    public Map<Identity, ResourceSnapshot> resources() { return Map.of(); }
    public StateAccess state() { throw new UnsupportedOperationException(); }
    public CallbackView current() { throw new UnsupportedOperationException(); }
    public void diagnose(Diagnostic diagnostic) { throw new GraphException("TRIAL_CONDITION_INVALID", 409); }
  }

  public long encodedBytes(PublicValue value, ValueType schema) {
    return (schema == null ? values.encodeTagged(value) : values.encodeCanonical(value, schema)).getBytes(UTF_8).length;
  }

  public RuntimeWindow windowFor(long time, Identity key) { throw new UnsupportedOperationException(); }
  public void diagnose(Diagnostic diagnostic) {
    count();
    diagnostics.add(diagnostic.code());
  }

  @Override public void close() {
    try {
      if (operators.size() == 2) operators.get(1).close();
    } finally {
      try {
        if (!operators.isEmpty()) operators.get(0).close();
      } finally {
        operators.clear();
        callbacks.clear();
      }
    }
  }
}
