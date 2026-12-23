package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 单键 SDK 单元测试替身，仅记录本地状态和计划时刻，不模拟 Worker 准入或持久化。 */
final class TestHost implements OperatorContext, OperatorContext.CallbackView, StateAccess, StateAccess.MapState, TimerAccess {
  final ResolvedNode node;
  final Map<Identity, ResourceSnapshot> resources;
  final Map<PublicValue, PublicValue> state = new HashMap<>();
  final List<Diagnostic> diagnostics = new ArrayList<>();
  TimerEvent timer;

  TestHost(ResolvedNode node, ResourceSnapshot snapshot) {
    this.node = node;
    resources = Map.of(snapshot.resourceId(), snapshot);
  }

  public Identity nodeId() { return node.nodeId(); }
  public Identity runScope() { return new Identity("field-unit"); }
  public PackageDigest packageDigest() { return node.packageDigest(); }
  public ConfigView config() { return node.canonicalConfig(); }
  public StateAccess state() { return this; }
  public TimerAccess timers() { return this; }
  public Map<Identity, ResourceSnapshot> resources() { return resources; }
  public void diagnose(Diagnostic diagnostic) { diagnostics.add(diagnostic); }
  public CallbackView current() { return this; }
  public PublicValue businessKey() { return new TextValue("P101"); }
  public Identity keyDomain() { return new Identity("asset"); }
  public Kind kind() { return Kind.EVENT; }
  public TimestampValue processingTime() { return new TimestampValue(0, 0); }
  public TimestampValue watermark() { return null; }
  public ValueState value(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
  public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
  public MapState map(StateDescriptor descriptor) {
    if (!node.stateDescriptors().contains(descriptor)) throw new AssertionError(descriptor);
    return this;
  }
  public FieldValue get(PublicValue key) { return state.containsKey(key) ? FieldValue.of(state.get(key)) : FieldValue.missing(); }
  public void put(PublicValue key, PublicValue value) { state.put(key, value); }
  public void remove(PublicValue key) { state.remove(key); }
  public void clear() { state.clear(); }
  public List<StateAccess.Entry> read(long offset, int limit) { throw new UnsupportedOperationException(); }
  public MapState inNamespace(PublicValue namespace) { throw new UnsupportedOperationException(); }
  public void register(Identity name, TimestampValue time, PublicValue payload) {
    if (timer != null) throw new AssertionError("duplicate timer");
    timer = new TimerEvent(name, time, 1, 1, payload);
  }
  public void cancel(Identity name) { throw new UnsupportedOperationException(); }
}
