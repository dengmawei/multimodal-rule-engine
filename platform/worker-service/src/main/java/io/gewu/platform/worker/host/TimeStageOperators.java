package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionFrame.Emission;
import io.gewu.platform.plan.ExecutionFrame.OutputKind;
import io.gewu.platform.plan.ExecutionFrame.Progress;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.TimeOperatorRunner.OperatorBinding;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 本阶段内按冻结边调用各包。阶段外记录只进入候选帧，调用器不发送中间交换。 */
final class TimeStageOperators implements AutoCloseable {
  private final List<Node> chain;
  private final ResolvedNode stateOwner;
  private final TimeProfile profile;
  private final EventRecordJsonCodec events = new EventRecordJsonCodec();

  TimeStageOperators(Identity scope, TimeProfile profile, List<OperatorBinding> entries) {
    if (entries.isEmpty() || (profile == TimeProfile.POINT_EVENT_TIME_MS_V1 && entries.size() != 1)) {
      throw new IllegalArgumentException("WORKER_TIME_STAGE_EMPTY_OR_UNSUPPORTED");
    }
    this.profile = profile;
    this.chain = entries.stream().map(binding -> new Node(scope, binding)).toList();
    var stateful = entries.stream().map(OperatorBinding::node).filter(node -> !node.stateDescriptors().isEmpty()).toList();
    if (stateful.size() > 1) throw new IllegalArgumentException("WORKER_TIME_STAGE_STATE_OWNERS_UNSUPPORTED");
    stateOwner = stateful.isEmpty() ? entries.get(0).node() : stateful.get(0);

    for (int index = 0; index < entries.size(); index++) {
      var current = entries.get(index);
      var declared = current.node().outputContracts();
      var outgoing = declared.get(current.outputPort().value());
      if (!profile.accepts(current.inputContract()) || outgoing == null
          || declared.values().stream().anyMatch(contract -> !profile.accepts(contract))
          || TimeProfile.require(current.node().requirements().time().profile()) != profile
          || (profile == TimeProfile.POINT_EVENT_TIME_MS_V1 && declared.size() != 1)) {
        throw new IllegalArgumentException("WORKER_TIME_OPERATOR_CONTRACT_UNSUPPORTED");
      }
      if (index + 1 < entries.size() && !outgoing.equals(entries.get(index + 1).inputContract())) {
        throw new IllegalArgumentException("WORKER_TIME_STAGE_EDGE_CONTRACT_MISMATCH");
      }
    }
  }

  void open() {
    chain.forEach(Node::open);
  }

  ResolvedNode stateOwner() {
    return stateOwner;
  }

  boolean ownsTimer(Identity node) {
    return chain.stream().anyMatch(entry -> entry.binding.node().nodeId().equals(node)
        && entry.binding.node().requiredCapabilities().contains("EVENT_TIME_TIMER_V1"));
  }

  boolean supportsBoundedEnd() {
    return chain.get(0).binding.node().requirements().time().boundedEndRequired();
  }

  boolean requiresContinuousInput() {
    return chain.get(0).binding.node().requiredCapabilities().contains("CONTINUOUS_POINT_INPUT_V1");
  }

  Identity outputPort() {
    return chain.get(chain.size() - 1).binding.outputPort();
  }

  void invoke(PublicValue key, ExecutionRound round, Progress progress, OperatorContext.Kind kind,
      ManagedValueState state, ManagedTimerService timers, List<Emission> outputs, EventRecord event) {
    var invocation = new Invocation(key, round, progress, state, timers, outputs);
    switch (kind) {
      case EVENT -> invocation.forward(0, List.of(event));
      case TIMER -> {
        for (int index = 0; index < chain.size(); index++) {
          if (chain.get(index).binding.node().nodeId().equals(round.timer().nodeId())) {
            invocation.forward(index + 1, invocation.call(index, kind, null));
            return;
          }
        }
        throw new IllegalStateException("WORKER_TIME_TIMER_OWNER_MISMATCH");
      }
      case WATERMARK, INPUT_END -> {
        for (int index = 0; index < chain.size(); index++) {
          invocation.forward(index + 1, invocation.call(index, kind, null));
        }
      }
      default -> throw new IllegalArgumentException("WORKER_TIME_CALLBACK_KIND_UNSUPPORTED");
    }
  }

  private final class Invocation {
    private final PublicValue key;
    private final ExecutionRound round;
    private final Progress progress;
    private final ManagedValueState state;
    private final ManagedTimerService timers;
    private final List<Emission> outputs;
    private int produced;
    private int bytes;

    private Invocation(PublicValue key, ExecutionRound round, Progress progress,
        ManagedValueState state, ManagedTimerService timers, List<Emission> outputs) {
      this.key = key;
      this.round = round;
      this.progress = progress;
      this.state = state;
      this.timers = timers;
      this.outputs = outputs;
    }

    private void forward(int start, List<EventRecord> records) {
      for (int index = start; index < chain.size() && !records.isEmpty(); index++) {
        var next = new ArrayList<EventRecord>();
        for (var record : records) next.addAll(call(index, OperatorContext.Kind.EVENT, record));
        records = next;
      }
    }

    private List<EventRecord> call(int index, OperatorContext.Kind kind, EventRecord event) {
      var node = chain.get(index);
      var spec = node.binding;
      var caps = spec.node().requiredCapabilities();
      var published = progress == null ? null : progress.published();
      var forwarded = new ArrayList<EventRecord>();
      if (event != null) requireContract(event, spec.inputContract());

      // 状态句柄与 Collector 只在当前插件回调中可用。回调失败会放弃整帧的工作集。
      var profileId = round.binding().timeProfile();
      var target = kind == OperatorContext.Kind.TIMER && NodeRequirements.Time.usesBoundedStageTime(profileId)
          && progress != null ? progress.pending() : null;
      node.context.enterTime(key, round.observedTime(), published, target, kind, state, timers);
      try (var invocation = new PluginInvocationScope(node.operator.getClass().getClassLoader())) {
        var view = node.context.current();
        OutputCollector collector = (port, value) -> {
          view.kind();
          var contract = spec.node().outputContracts().get(port);
          if (contract == null || produced >= SampleRound.MAX_OUTPUTS || profile.isLate(value.eventTime(), published)) {
            throw new IllegalArgumentException("WORKER_TIME_OUTPUT_CONTRACT_OR_LIMIT");
          }
          var effect = effectId(round, port, produced++);
          var trace = event == null ? Map.<String, Identity>of("trigger", round.triggerId())
              : Map.of("parent", event.eventId());
          var record = new EventRecord(effect, value, trace);
          requireContract(record, contract);
          var payload = events.encode(record);
          bytes += payload.getBytes(StandardCharsets.UTF_8).length;
          if (bytes > SampleRound.MAX_EVENT_BYTES) throw new IllegalArgumentException("WORKER_TIME_OUTPUT_BYTE_LIMIT");

          if (index + 1 < chain.size() && spec.outputPort().value().equals(port)) {
            if (!key.equals(record.entityKey())) throw new IllegalArgumentException("WORKER_TIME_INTERNAL_KEY_MISMATCH");
            forwarded.add(record);
          } else {
            // 冻结拓扑只允许出阶段的常规端口和显式审计终端，两者由控制面在 R 后处置。
            outputs.add(new Emission(effect, new Identity(port), OutputKind.DATA, null, payload));
          }
        };
        switch (kind) {
          case EVENT -> node.operator.onEvent(new InputEvent(spec.inputPort().value(), event), collector);
          case WATERMARK -> {
            if (caps.contains("WATERMARK_AWARE_V1")) {
              if (!(node.operator instanceof WatermarkAware aware)) {
                throw new IllegalStateException("WORKER_WATERMARK_SPI_MISSING");
              }
              aware.onWatermark(new WatermarkEvent(round.binding().timeProfile(), progress.pending(), false, null, null),
                  collector);
            }
          }
          case TIMER -> {
            if (!(node.operator instanceof TimerAware aware)) throw new IllegalStateException("WORKER_TIMER_SPI_MISSING");
            var timer = round.timer();
            aware.onTimer(new TimerEvent(timer.timerName(), timer.dueTime(), timer.generation(), timer.occurrence(),
                ManagedTimerService.payload(timer)), collector);
          }
          case INPUT_END -> {
            if (profile == TimeProfile.POINT_EVENT_TIME_MS_V1 || caps.contains("BOUNDED_FINALIZE_BEFORE_TERMINAL")) {
              if (!caps.contains("BOUNDED_FINALIZE_BEFORE_TERMINAL") || !(node.operator instanceof WatermarkAware aware)) {
                throw new IllegalStateException("WORKER_BOUNDED_FINALIZATION_SPI_MISSING");
              }
              aware.onWatermark(new WatermarkEvent(round.binding().timeProfile(), published, true,
                  round.control().analysisEnd(), round.control().targetTime()), collector);
            }
          }
          default -> throw new IllegalArgumentException("WORKER_TIME_CALLBACK_KIND_UNSUPPORTED");
        }
      } finally {
        node.context.exit();
      }
      return forwarded;
    }
  }

  private void requireContract(EventRecord event, EventContract contract) {
    events.requireContract(event, contract);
    if ((profile == TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1 || profile == TimeProfile.INTERVAL_COVERAGE_EVENT_TIME_MS_V1
        || profile == TimeProfile.MODE_COVERAGE_EVENT_TIME_MS_V1)
        && event.change() instanceof RecordChange.Upsert change) {
      if (!event.eventTime().equals(event.payload().values().get("effectiveTime"))) {
        throw new IllegalArgumentException("WORKER_TIME_UPDATE_EFFECTIVE_TIME_MISMATCH");
      }
      if (!(event.entityKey() instanceof TextValue key) || !key.value().equals(change.resultKey().value())) {
        throw new IllegalArgumentException(profile == TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1
            ? "WORKER_TIME_UPDATE_GROUP_KEY_MISMATCH" : "WORKER_TIME_UPDATE_ENTITY_KEY_MISMATCH");
      }
    }
  }

  static Identity effectId(ExecutionRound round, String port, int ordinal) {
    var digest = PlanningFingerprint.of("time-output-v1", List.of(round.triggerId(), new Identity(port), ordinal));
    return new Identity("effect-" + digest.value().substring(7));
  }

  @Override public void close() {
    for (int index = chain.size() - 1; index >= 0; index--) chain.get(index).close();
  }

  private static final class Node {
    private final OperatorBinding binding;
    private final OperatorExecutionContext context;
    private Operator operator;

    private Node(Identity scope, OperatorBinding binding) {
      this.binding = binding;
      this.context = new OperatorExecutionContext(scope, binding.node(), binding.resources());
    }

    private void open() {
      var factory = binding.factory();
      try (var invocation = new PluginInvocationScope(factory.getClass().getClassLoader())) {
        operator = Objects.requireNonNull(factory.create(binding.node(), context));
        operator.open();
      }
    }

    private void close() {
      if (operator == null) return;
      try (var invocation = new PluginInvocationScope(operator.getClass().getClassLoader())) {
        operator.close();
      }
      operator = null;
    }
  }
}
