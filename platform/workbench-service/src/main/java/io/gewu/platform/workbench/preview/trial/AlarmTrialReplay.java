package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.Action;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.contracts.RuntimeCommit.Partition;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.GroupTemperatureSnapshot;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import java.util.stream.Collectors;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 每次试算独占一个机组的原报、进度和回调帧。只接入核准的五个算子，没有正式分区、提交器或外发端。 */
final class AlarmTrialReplay implements ManagedCallbacks.Host, AutoCloseable {
  private static final int SOURCE = 0, CONDITION = 1, ALARM = 2, MAPPING = 3, COUNT = 4;
  private record Pending(long at, int sequence, String member, Reading row) {}
  private record Due(int index, Action action) {}
  private final TrialPlan plan;
  private final List<OperatorFactory> factories;
  private final Identity run = new Identity("trial-" + UUID.randomUUID());
  private final List<Operator> operators = new ArrayList<>();
  private final Map<Integer, ManagedCallbacks> callbacks = new HashMap<>();
  private final Map<Integer, ManagedFrame> frames = new HashMap<>();
  private final Map<String, Long> markers = new HashMap<>();
  private final Map<String, Reading> latest = new TreeMap<>();
  private final PriorityQueue<Pending> pending = new PriorityQueue<>(Comparator.comparingLong(Pending::at)
      .thenComparingInt(Pending::sequence));
  private final List<Value> actual = new ArrayList<>();
  private final List<String> records = new ArrayList<>();
  private final List<String> diagnostics = new ArrayList<>();
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private long clock;
  private Long progress;
  private int sequence;
  private long revision;
  private int budget = 1024;
  private int bytes;

  AlarmTrialReplay(TrialPlan plan, List<OperatorFactory> factories) {
    this.plan = plan;
    this.factories = List.copyOf(factories);
  }

  Result replay(Script script) {
    require(script.expectedThrough() >= 0 && !script.expected().isEmpty(), "TRIAL_EXPECTATION_REQUIRED");
    open();
    var trace = new ArrayList<Trace>();
    for (var step : script.steps()) {
      require(step.atMillis() >= clock, "TRIAL_CLOCK_REGRESSION");
      clock = step.atMillis();
      var kind = step.kind();
      var member = step.source();
      boolean control = kind == Kind.CLOCK || kind == Kind.RESTART;
      require(control ? member == null : member != null && plan.sources().contains(new Identity(member)),
          "TRIAL_SOURCE_MISMATCH");
      require(kind != Kind.CUTOFF, "TRIAL_CLOCK_MISMATCH");
      require((kind == Kind.DATA) == (step.event() != null)
          && (kind == Kind.DATA) == (step.receivedMillis() != null)
          && (kind == Kind.PROGRESS) == (step.throughMillis() != null), "TRIAL_STEP_INVALID");

      var decision = kind.name();
      Long sampled = null;
      if (kind == Kind.DATA) {
        require(step.receivedMillis() >= 0 && step.receivedMillis() <= clock, "TRIAL_EVENT_INVALID");
        var assets = plan.sampleSnapshot();
        var matches = streams.parse(assets.stream(), 0, ++sequence, step.event()).stream()
            .map(assets::resolve).flatMap(Optional::stream).toList();
        require(matches.size() == 1 && matches.get(0).assetId().value().equals(member), "TRIAL_SOURCE_MISMATCH");
        var row = matches.get(0).reading();
        sampled = row.timestampMillis();
        require(sampled >= 0, "TRIAL_EVENT_INVALID");
        if (markers.containsKey(member) && sampled < markers.get(member)) {
          decision = "LATE";
        } else {
          if (pending.size() >= 64) throw new GraphException("TRIAL_BUFFER_LIMIT", 413);
          pending.add(new Pending(sampled, sequence, member, row));
          decision = "BUFFERED";
        }
      } else if (kind == Kind.PROGRESS) {
        long marker = step.throughMillis();
        require(marker <= clock && marker >= markers.getOrDefault(member, 0L), "TRIAL_BOUNDARY_INVALID");
        markers.put(member, marker);
        if (markers.size() == plan.sources().size()) advance(Collections.min(markers.values()));
      } else if (kind == Kind.RESTART) {
        // 重开插件，保留本次隔离会话的最新原报、未决队列、进度、状态和动作代次。
        close();
        open();
      }
      var due = next();
      trace.add(new Trace(kind, clock, member, step.receivedMillis(), sampled, step.throughMillis(), decision,
          pending.size(), due == null ? null : due.action().dueMillis()));
    }

    boolean waiting = progress == null || progress < script.expectedThrough() || !pending.isEmpty()
        || frames.get(COUNT).timers().values().stream().anyMatch(t -> t.action().slot().value().startsWith("final."));
    boolean mismatch = actual.size() > script.expected().size()
        || !actual.equals(script.expected().subList(0, actual.size()));
    var status = mismatch ? "FAILED" : waiting ? "WAITING" : actual.equals(script.expected()) ? "COMPLETED" : "FAILED";
    return new Result(run.value(), status, trace, script.expected(), actual, records, diagnostics);
  }

  /** 所有成员的可信进度共同封闭左侧。每次只替换一泵，过期、缺测都由正式快照契约处理。 */
  private void advance(long boundary) {
    if (progress != null && progress == boundary) return;
    var time = new ManagedCallbacks.Observation(clock, progress, boundary);
    while (!pending.isEmpty() && pending.peek().at() < boundary) {
      var item = pending.remove();
      drain(item.at(), time);
      latest.put(item.member(), item.row());
      var snapshot = GroupTemperatureSnapshot.capture(plan.sampleSnapshot(), latest.values(), item.at(),
          plan.validMillis(), ++revision);
      var source = single(SOURCE, "connector", snapshot);
      require(source.equals(snapshot), "TRIAL_SOURCE_MISMATCH");
      accept(ALARM, single(CONDITION, "in", source), time);
    }
    drain(boundary, time);
    progress = boundary;
  }

  private EventRecord single(int index, String input, EventRecord event) {
    count();
    var result = new ArrayList<EventRecord>();
    operators.get(index).onEvent(new InputEvent(input, event), (port, record) -> {
      require(result.isEmpty(), "TRIAL_OUTPUT_INVALID");
      result.add(output(index, port, record, event.eventId()));
    });
    require(result.size() == 1, "TRIAL_OUTPUT_INVALID");
    return result.get(0);
  }

  /** 先关闭旧计数窗，再接同刻的新转换。每次回调后重新读取有效动作，避免执行已被取代的定时器。 */
  private Due next() {
    return frames.entrySet().stream().flatMap(e -> e.getValue().timers().values().stream()
        .map(t -> new Due(e.getKey(), t.action()))).min(Comparator.comparingLong((Due d) -> d.action().dueMillis())
        .thenComparingInt(d -> -d.index()).thenComparing(d -> d.action().slot().value())).orElse(null);
  }

  private void drain(long through, ManagedCallbacks.Observation time) {
    for (var due = next(); due != null && due.action().dueMillis() <= through; due = next()) {
      count();
      int i = due.index();
      frames.put(i, callbacks.get(i).onTimer(frames.get(i), time, (TimerAwareV2) operators.get(i),
          due.action(), collect(i, time)));
    }
  }

  private void accept(int index, EventRecord event, ManagedCallbacks.Observation time) {
    count();
    frames.put(index, callbacks.get(index).onEvent(frames.get(index), time, operators.get(index),
        new InputEvent("in", event), collect(index, time)));
  }

  private EventRecord output(int index, String port, OutputRecord record, Identity id) {
    require("out".equals(port) && record.entityKey().equals(new TextValue(plan.group().value())), "TRIAL_OUTPUT_INVALID");
    var node = plan.chain().get(index).resolved();
    // 映射所需的来源只来自本次实际执行的告警节点，脚本无法注入 trace。
    var event = new EventRecord(id, record, index == ALARM
        ? Map.of("sourceNodeId", node.nodeId(), "sourcePortId", new Identity(port)) : Map.of());
    events.requireContract(event, node.outputContracts().get(port));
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
      var fields = record.payload().values();
      long at = record.eventTime().instant().toEpochMilli();
      if (index == ALARM) actual.add(new Value(at, ((TextValue) fields.get("transition")).value()));
      if (index < COUNT) {
        accept(index + 1, event, time);
      } else {
        // 逐项保留可用性，不能把缺少泵级对象的去重项显示成零。
        var summary = fields.keySet().stream().filter(k -> k.endsWith("Status")).sorted().map(k -> {
          var name = k.substring(0, k.length() - "Status".length());
          var value = fields.get(name);
          return name + "=" + (value == NullValue.INSTANCE ? "UNAVAILABLE" : ((Int64Value) value).value())
              + "/" + ((TextValue) fields.get(k)).value();
        }).collect(Collectors.joining(","));
        actual.add(new Value(at, summary));
      }
    };
  }

  public RuntimeWindow windowFor(long time, Identity branch) {
    var config = plan.chain().get(COUNT).resolved().canonicalConfig().value().values();
    require(config.get("branch").equals(new TextValue(branch.value())), "TRIAL_CLOCK_MISMATCH");
    var window = ((ObjectValue) config.get("window")).values();
    long anchor = Long.parseLong(((TextValue) window.get("startMillis")).value());
    long width = Math.subtractExact(Long.parseLong(((TextValue) window.get("endMillis")).value()), anchor);
    long start = Math.subtractExact(time, Math.floorMod(Math.subtractExact(time, anchor), width));
    return new RuntimeWindow(RuntimeMessage.VERSION, branch, start, Math.addExact(start, width),
        RuntimeWindow.Policy.STRICT, RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
  }

  private void open() {
    for (int i = SOURCE; i <= COUNT; i++) {
      var spec = plan.chain().get(i);
      var node = spec.resolved();
      var stage = plan.compiled().graph().stages().get(i);
      OperatorContext context = new ConditionContext(node, run);
      if (i >= ALARM) {
        var owner = new BusinessKey(stage.demands().partition().keyDomain(), plan.group());
        plan.compiled().partitions().partition(stage.stageId(), owner);
        var partition = new Partition(plan.compiled().space(), run, new Identity("isolated"), stage.stageId(),
            new Identity("local"));
        var callback = new ManagedCallbacks(partition, node, ScenarioTrialBundle.ALARM_CAPS, spec.resourceSnapshots(), this);
        callbacks.put(i, callback);
        frames.putIfAbsent(i, callback.empty(owner));
        context = callback.context();
      }
      var operator = factories.get(i).create(node, context);
      operators.add(operator);
      require((i >= ALARM) == (operator instanceof TimerAwareV2), "TRIAL_CALLBACK_MISMATCH");
      operator.open();
    }
  }

  public long encodedBytes(PublicValue value, ValueType schema) {
    return (schema == null ? values.encodeTagged(value) : values.encodeCanonical(value, schema)).getBytes(UTF_8).length;
  }

  private void count() {
    if (--budget < 0) throw new GraphException("TRIAL_CALLBACK_LIMIT", 413);
  }

  public void diagnose(Diagnostic diagnostic) {
    count();
    diagnostics.add(diagnostic.code());
  }

  @Override public void close() {
    callbacks.clear();
    if (!operators.isEmpty()) {
      try { operators.remove(operators.size() - 1).close(); }
      finally { close(); }
    }
  }
}
