package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeWindow.Domain;
import io.gewu.platform.sdk.ManagedFrame.*;
import io.gewu.platform.sdk.OperatorContext.Kind;
import java.util.*;
import java.util.function.Consumer;

/**
 * 宿主持有的单节点回调适配器。只向算子交付 context()。调度、授权、进度证明及提交由宿主负责。
 * 每次传入已核实的工作集，异常时宿主丢弃本批全部候选（包括已收集的输出）。
 */
public final class ManagedCallbacks {
  public interface Host {
    /** 按声明校验并返回规范编码的字节数。schema 为空仅用于带类型标签的定时载荷。 */
    long encodedBytes(PublicValue value, ValueType schema);

    /** 按冻结分支解析左闭右开窗口。未声明的分支必须拒绝。 */
    RuntimeWindow windowFor(long eventMillis, Identity branch);

    void diagnose(Diagnostic diagnostic);
  }

  public record Observation(long clockMillis, Long watermarkMillis, Long targetMillis) {
    public Observation {
      if (watermarkMillis != null && targetMillis != null && targetMillis < watermarkMillis)
        throw new IllegalArgumentException("MANAGED_PROGRESS_REGRESSION");
    }
  }

  private final Partition partition;
  private final ResolvedNode node;
  private final ManagedProfile profile;
  private final Host host;
  private final Map<Identity, ResourceSnapshot> resources;
  private final ThreadLocal<Round> active = new ThreadLocal<>();
  private final OperatorContext context;

  public ManagedCallbacks(Partition partition, ResolvedNode node, Set<String> available,
      Map<Identity, ResourceSnapshot> resources, Host host) {
    this.partition = Objects.requireNonNull(partition);
    this.node = node;
    this.profile = ManagedProfile.require(node, available);
    this.resources = Map.copyOf(resources);
    this.host = Objects.requireNonNull(host);
    this.context = new Context();
  }

  public OperatorContext context() { return context; }

  public Owner owner(BusinessKey key) {
    if (!node.requirements().partition().keyDomain().equals(key.domain()))
      throw new IllegalArgumentException("MANAGED_KEY_DOMAIN_MISMATCH");
    return new Owner(partition.spaceId(), partition.runScope(), partition.stageId(), node.nodeId(), key);
  }

  public ManagedFrame empty(BusinessKey key) {
    return new ManagedFrame(owner(key), Map.of(), Map.of(), 0);
  }

  public ManagedFrame onEvent(ManagedFrame frame, Observation time, Operator operator,
      InputEvent input, OutputCollector output) {
    if (profile.entry() != ManagedProfile.Entry.EVENT || operator instanceof SamplingGroupOperator)
      throw new IllegalArgumentException("MANAGED_ENTRY_MISMATCH");
    return invoke(new Round(frame, time, Kind.EVENT), output, out -> operator.onEvent(input, out));
  }

  public ManagedFrame onSamplingGroup(ManagedFrame frame, Observation time, SamplingGroupOperator operator,
      SamplingGroup group, OutputCollector output) {
    if (profile.entry() != ManagedProfile.Entry.SAMPLING_GROUP || !node.nodeId().equals(group.nodeId())
        || !frame.owner().key().value().equals(group.sampling().rule().subjectId()))
      throw new IllegalArgumentException("MANAGED_GROUP_MISMATCH");
    return invoke(new Round(frame, time, Kind.EVENT), output, out -> operator.onSamplingGroup(group, out));
  }

  /** 单次登记只消费一次。取消、重设、重复唤醒和未到期均不进入业务回调。 */
  public ManagedFrame onTimer(ManagedFrame frame, Observation time, TimerAwareV2 operator,
      Action action, OutputCollector output) {
    var round = new Round(frame, time, Kind.TIMER);
    var slot = round.slot(action.slot(), action.domain());
    var registered = round.timers.get(slot);
    Long progress = time.targetMillis() == null ? time.watermarkMillis() : time.targetMillis();
    if (registered == null || !registered.action().equals(action)
        || !action.due(registered.action().generation(), progress, time.clockMillis())) return frame;

    round.timers.remove(slot);
    var event = new TimerEventV2(action, 1, registered.payload(), time.clockMillis());
    return invoke(round, output, out -> operator.onTimerV2(event, out));
  }

  private ManagedFrame invoke(Round round, OutputCollector output, Consumer<OutputCollector> callback) {
    if (active.get() != null) throw new IllegalStateException("MANAGED_CALLBACK_NESTED");
    active.set(round);
    try {
      callback.accept((port, value) -> {
        round.check();
        output.emit(port, value);
      });
      return new ManagedFrame(round.owner, round.states, round.timers, round.generation);
    } finally {
      active.remove();
    }
  }

  private Round current() {
    var round = active.get();
    if (round == null) throw new IllegalStateException("MANAGED_CALLBACK_EXPIRED");
    return round;
  }

  private final class Context implements OperatorContext {
    private final StateAccess state = new ManagedStates(node, ManagedCallbacks.this::current);

    @Override public Identity nodeId() { return node.nodeId(); }
    @Override public Identity runScope() { return partition.runScope(); }
    @Override public PackageDigest packageDigest() { return node.packageDigest(); }
    @Override public ConfigView config() { return node.canonicalConfig(); }
    @Override public StateAccess state() { return state; }
    @Override public Map<Identity,ResourceSnapshot> resources() { return resources; }
    @Override public void diagnose(Diagnostic diagnostic) { host.diagnose(diagnostic); }
    @Override public CallbackView current() { return ManagedCallbacks.this.current(); }
    @Override public ManagedTime managedTime() { return ManagedCallbacks.this.current(); }
  }

  private static TimestampValue stamp(Long millis) {
    return millis == null ? null : new TimestampValue(Math.floorDiv(millis, 1000),
        Math.floorMod(millis, 1000) * 1_000_000);
  }

  /** 引用相等且仍绑定本线程才有权访问，即使下一回调恰好使用相同业务键也不能复用。 */
  final class Round implements OperatorContext.CallbackView, ManagedTime {
    private final Owner owner;
    private final Observation time;
    private final Kind kind;
    final Map<Cell,PublicValue> states;
    private final Map<Slot,Registration> timers;
    private long generation;

    Round(ManagedFrame frame, Observation time, Kind kind) {
      owner = frame.owner();
      if (!owner.equals(owner(owner.key()))
          || frame.states().keySet().stream().anyMatch(c -> !node.stateDescriptors().contains(c.descriptor()))
          || frame.timers().keySet().stream().anyMatch(s -> !profile.supports(s.domain())))
        throw new IllegalArgumentException("MANAGED_FRAME_MISMATCH");

      this.time = Objects.requireNonNull(time);
      this.kind = kind;
      states = new HashMap<>(frame.states());
      timers = new HashMap<>(frame.timers());
      generation = frame.lastGeneration();
    }

    void check() {
      if (active.get() != this) throw new IllegalStateException("MANAGED_CALLBACK_EXPIRED");
    }

    @Override public PublicValue businessKey() { check(); return new TextValue(owner.key().value().value()); }
    @Override public Identity keyDomain() { check(); return owner.key().domain(); }
    @Override public Kind kind() { check(); return kind; }
    @Override public TimestampValue processingTime() { check(); return stamp(time.clockMillis()); }
    @Override public TimestampValue watermark() { check(); return stamp(time.watermarkMillis()); }
    @Override public TimestampValue targetWatermark() { check(); return stamp(time.targetMillis()); }

    void save(Cell cell, PublicValue value, ValueType schema) {
      long bytes = host.encodedBytes(Objects.requireNonNull(value), schema);
      if (bytes < 1 || bytes > cell.descriptor().resourceLimit().maximumBytes())
        throw new IllegalStateException("MANAGED_STATE_BYTES_EXCEEDED");
      states.put(cell, value);
    }

    @Override public RuntimeWindow windowFor(long eventMillis, Identity branch) {
      check();
      if (!profile.storage().contains(ManagedProfile.Storage.WINDOW))
        throw new UnsupportedOperationException("MANAGED_WINDOW_UNAVAILABLE");
      var window = host.windowFor(eventMillis, branch);
      if (!branch.equals(window.branchId()) || !window.contains(eventMillis))
        throw new IllegalArgumentException("MANAGED_WINDOW_MISMATCH");
      return window;
    }

    void requireWindow(PublicValue namespace) {
      if (!(namespace instanceof ObjectValue fields)
          || !(fields.values().get("branch") instanceof TextValue branch)
          || !(fields.values().get("start") instanceof Int64Value start)
          || !namespace.equals(ManagedTime.namespace(windowFor(start.value(), new Identity(branch.value())))))
        throw new IllegalArgumentException("MANAGED_WINDOW_MISMATCH");
    }

    private Slot slot(Identity name, Domain domain) {
      if (!profile.supports(domain)) throw new UnsupportedOperationException("MANAGED_CLOCK_UNAVAILABLE");
      return new Slot(name, domain);
    }

    @Override public void register(Identity name, Domain domain, long dueMillis, PublicValue payload) {
      check();
      var slot = slot(name, domain);
      if (!timers.containsKey(slot) && timers.size() >= ManagedProfile.MAX_TIMERS)
        throw new IllegalStateException("MANAGED_TIMER_LIMIT");
      if (payload != null) {
        long bytes = host.encodedBytes(payload, null);
        if (bytes < 1 || bytes > ManagedProfile.MAX_BYTES)
          throw new IllegalStateException("MANAGED_PAYLOAD_LIMIT");
      }

      // 每个 Owner 保留一个高水位。取消或消费后再登记也不会复用原代次。
      generation = Math.incrementExact(generation);
      var action = new Action(owner.nodeId(), owner.key(), name, domain, dueMillis, generation);
      timers.put(slot, new Registration(action, payload));
    }

    @Override public void cancel(Identity name, Domain domain) {
      check();
      timers.remove(slot(name, domain));
    }
  }
}
