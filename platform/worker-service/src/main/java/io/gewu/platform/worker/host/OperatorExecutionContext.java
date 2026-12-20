package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.plan.SampleState;
import java.util.*;

final class OperatorExecutionContext implements OperatorContext {
  private final Identity runScope;
  private final ResolvedNode node;
  private final Map<Identity,ResourceSnapshot> resources;
  private final ThreadLocal<EventView> active = new ThreadLocal<>();
  private final ThreadLocal<AsyncAccess> asyncRequests = new ThreadLocal<>();
  private final ThreadLocal<TimerAccess> asyncTimers = new ThreadLocal<>();
  private final StateAccess stateAccess=new Values();

  OperatorExecutionContext(Identity runScope,ResolvedNode node) {
    this(runScope, node, Map.of());
  }

  OperatorExecutionContext(Identity runScope, ResolvedNode node, Map<Identity, ResourceSnapshot> resources) {
    this.runScope = runScope;
    this.node = node;
    this.resources = Map.copyOf(resources);
  }
  @Override public Identity runScope() { return runScope; }
  @Override public Identity nodeId() { return node.nodeId(); }
  @Override public PackageDigest packageDigest() { return node.packageDigest(); }
  @Override public ConfigView config() { return node.canonicalConfig(); }
  @Override public Map<Identity,ResourceSnapshot> resources() { return resources; }
  @Override public StateAccess state() { return stateAccess; }
  @Override public AsyncAccess async() {
    var view = active.get();
    var requests = asyncRequests.get();
    if (view == null || view.kind() != Kind.EVENT || requests == null)
      throw new IllegalStateException("STRICT_ASYNC_ONLY_ON_EVENT");
    return (operation, parameters, continuation) -> {
      view.check();
      requests.request(operation, parameters, continuation);
    };
  }
  @Override public TimerAccess timers() {
    var view = active.get();
    var registrations = asyncTimers.get();
    if (registrations != null && view != null && node.requiredCapabilities().contains("EVENT_TIME_TIMER_V1"))
      return new TimerAccess() {
        public void register(Identity name, PublicValue.TimestampValue due, PublicValue payload) {
          view.check();
          registrations.register(name,due,payload);
        }
        public void cancel(Identity name) { view.check(); registrations.cancel(name); }
      };
    if (view == null || view.timers == null || !node.requiredCapabilities().contains("EVENT_TIME_TIMER_V1")) {
      throw new UnsupportedOperationException("WORKER_EVENT_TIME_TIMER_UNAVAILABLE");
    }
    return new TimerAccess() {
      @Override public void register(Identity name, PublicValue.TimestampValue due, PublicValue payload) {
        view.check();
        view.timers.register(node.nodeId(), name, due, payload);
      }
      @Override public void cancel(Identity name) {
        view.check();
        view.timers.cancel(node.nodeId(), name);
      }
    };
  }
  @Override public CallbackView current() {
    var value=active.get();
    if (value==null) throw new IllegalStateException("WORKER_NO_ACTIVE_CALLBACK");
    return value;
  }
  @Override public void diagnose(Diagnostic diagnostic) { java.util.Objects.requireNonNull(diagnostic); }

  void enter(EventRecord event,PublicValue.TimestampValue clock,Map<String,String> workingState) {
    enterKeyed(event.entityKey(), clock, workingState);
  }

  /** KEY_BY ????????????????????????????????? */
  void enterKeyed(PublicValue key, PublicValue.TimestampValue clock, Map<String,String> workingState) {
    if (active.get()!=null) throw new IllegalStateException("WORKER_CALLBACK_ALREADY_ACTIVE");
    active.set(new EventView(Objects.requireNonNull(key), clock, null, null, Kind.EVENT, workingState, null, null));
  }

  void enterTime(PublicValue key, PublicValue.TimestampValue clock, PublicValue.TimestampValue watermark,
      PublicValue.TimestampValue targetWatermark, Kind kind, ManagedValueState state, ManagedTimerService timers) {
    if (active.get() != null) throw new IllegalStateException("WORKER_CALLBACK_ALREADY_ACTIVE");
    active.set(new EventView(key, clock, watermark, targetWatermark, kind, null, state, timers));
  }

  void enterAsync(EventRecord event, PublicValue.TimestampValue clock, Map<String,String> state,
      Kind kind, AsyncAccess requests, TimerAccess registrations, PublicValue.TimestampValue targetWatermark) {
    if (active.get() != null) throw new IllegalStateException("WORKER_CALLBACK_ALREADY_ACTIVE");
    active.set(new EventView(event.entityKey(), clock, null, targetWatermark, kind, state, null, null));
    if (requests != null) asyncRequests.set(requests);
    if (registrations != null) asyncTimers.set(registrations);
  }

  void exit() { asyncRequests.remove(); asyncTimers.remove(); active.remove(); }

  private final class EventView implements CallbackView {
    private final PublicValue key;
    private final PublicValue.TimestampValue clock;
    private final PublicValue.TimestampValue watermark;
    private final PublicValue.TimestampValue targetWatermark;
    private final Kind kind;
    private final Map<String,String> workingState;
    private final ManagedValueState timedState;
    private final ManagedTimerService timers;
    EventView(PublicValue key, PublicValue.TimestampValue clock, PublicValue.TimestampValue watermark,
        PublicValue.TimestampValue targetWatermark,
        Kind kind, Map<String,String> workingState, ManagedValueState timedState, ManagedTimerService timers) {
      this.key = key;
      this.clock = clock;
      this.watermark = watermark;
      this.targetWatermark = targetWatermark;
      this.kind = kind;
      this.workingState = workingState;
      this.timedState = timedState;
      this.timers = timers;
    }
    private void check() {
      if (active.get()!=this) throw new IllegalStateException("WORKER_CALLBACK_EXPIRED");
    }
    @Override public PublicValue businessKey() { check(); return key; }
    @Override public Identity keyDomain() { check(); return node.requirements().partition().keyDomain(); }
    @Override public Kind kind() { check(); return kind; }
    @Override public PublicValue.TimestampValue processingTime() { check(); return clock; }
    @Override public PublicValue.TimestampValue watermark() { check(); return watermark; }
    @Override public PublicValue.TimestampValue targetWatermark() { check(); return targetWatermark; }
  }

  private Map<String,String> workingState() {
    var event=active.get();
    if (event==null || event.workingState==null) throw new IllegalStateException("WORKER_NO_ACTIVE_STATE_CALLBACK");
    return event.workingState;
  }

  private final class Values implements StateAccess {
    @Override public ValueState value(StateDescriptor descriptor) {
      if (!node.stateDescriptors().contains(descriptor)) throw new IllegalArgumentException("WORKER_STATE_UNDECLARED");
      var profile = node.requirements().time().profile();
      if (NodeRequirements.Time.usesMilliseconds(profile)) {
        ManagedValueState.require(descriptor);
        return new TimedValueHandle(descriptor, null, null);
      }
      SampleState.requireDescriptor(descriptor);
      return new ValueHandle(descriptor);
    }
    @Override public MapState map(StateDescriptor descriptor) {
      if (!node.stateDescriptors().contains(descriptor) || !node.requiredCapabilities().contains("KEYED_STATE_V1")
          || !descriptor.keySemantics().equals(node.requirements().partition().keySemantics()))
        throw new IllegalArgumentException("WORKER_STATE_UNDECLARED");
      return new ManagedMapState(descriptor, OperatorExecutionContext.this::workingState);
    }
    @Override public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException("WORKER_STATE_KIND_UNSUPPORTED"); }
  }

  private final class TimedValueHandle implements StateAccess.ValueState {
    private final StateDescriptor descriptor;
    private final String namespace;
    private final EventView bound;

    TimedValueHandle(StateDescriptor descriptor, String namespace, EventView bound) {
      this.descriptor = descriptor;
      this.namespace = namespace;
      this.bound = bound;
    }

    private EventView timeView() {
      if (bound != null) bound.check();
      var view = active.get();
      if (view == null || view.timedState == null) {
        throw new IllegalStateException("WORKER_NO_ACTIVE_STATE_CALLBACK");
      }
      return view;
    }

    @Override public FieldValue read() { return timeView().timedState.read(descriptor, namespace); }
    @Override public void update(PublicValue value) { timeView().timedState.update(descriptor, namespace, value); }
    @Override public void clear() { timeView().timedState.clear(descriptor, namespace); }

    @Override public StateAccess.ValueState inNamespace(PublicValue value) {
      var view = timeView();
      if (!node.requiredCapabilities().contains("NAMESPACED_VALUE_STATE_V1")) {
        throw new UnsupportedOperationException("WORKER_STATE_NAMESPACE_UNAVAILABLE");
      }
      return new TimedValueHandle(descriptor, ManagedValueState.namespace(descriptor, value), view);
    }
  }

  private final class ValueHandle implements StateAccess.ValueState {
    private final StateDescriptor descriptor;
    ValueHandle(StateDescriptor descriptor) { this.descriptor=descriptor; }
    @Override public FieldValue read() {
      String encoded=workingState().get(descriptor.stateName());
      return encoded==null ? FieldValue.missing() : FieldValue.of(SampleState.decode(descriptor,encoded));
    }
    @Override public void update(PublicValue value) {
      workingState().put(descriptor.stateName(),SampleState.encode(descriptor,value));
    }
    @Override public void clear() { workingState().remove(descriptor.stateName()); }
    @Override public StateAccess.ValueState inNamespace(PublicValue namespace) {
      throw new UnsupportedOperationException("WORKER_STATE_NAMESPACE_UNSUPPORTED");
    }
  }
}
