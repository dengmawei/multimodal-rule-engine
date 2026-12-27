package io.gewu.examples.alarm;

import io.gewu.examples.conditions.NamedCondition;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.util.*;
import static io.gewu.examples.alarm.Samples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 隔离验证按指定进度投递原动作，状态副本和时钟权限仍用 SDK 校验。 */
final class Harness implements ManagedCallbacks.Host, AutoCloseable {
  final List<OutputRecord> events = new ArrayList<>();
  final List<String> diagnostics = new ArrayList<>();
  final Map<String, ManagedFrame> frames = new HashMap<>();
  final Operator condition;
  final ResolvedNode plan;
  final ManagedCallbacks callbacks;
  final Operator operator;
  private int revision;

  Harness(String json) throws IOException {
    this(new SustainedAlarm(), Samples.plan(new SustainedAlarm(), json, condition().outputContracts().get("out")));
  }

  Harness(OperatorFactory factory, ResolvedNode plan) throws IOException {
    this.plan = plan;
    assertTrue(plan.diagnostics().isEmpty(), plan.diagnostics()::toString);
    var partition = new Partition(new Identity("space"), new Identity("run"), new Identity("version"),
        new Identity("stage"), new Identity("partition"));
    callbacks = new ManagedCallbacks(partition, plan, plan.requiredCapabilities(), Map.of(), this);
    operator = factory.create(plan, callbacks.context());
    condition = new NamedCondition().create(condition(), callbacks.context());
    operator.open();
    condition.open();
  }

  @Override public void close() { operator.close(); condition.close(); }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    return new PublicValueJsonCodec().encodeCanonical(value, schema).getBytes(UTF_8).length;
  }
  @Override public RuntimeWindow windowFor(long millis, Identity branch) { throw new AssertionError(); }
  @Override public void diagnose(Diagnostic diagnostic) { diagnostics.add(diagnostic.code()); }

  private void emit(String port, OutputRecord record) {
    assertEquals("out", port);
    new EventRecordJsonCodec().requireContract(new EventRecord(new Identity("out"), record, Map.of()),
        plan.outputContracts().get(port));
    events.add(record);
  }

  Map<String, PublicValue> status(String key) {
    return ((ObjectValue) frames.get(key).states().values().iterator().next()).values();
  }

  void row(long at, Integer value) { row("U01", at, value, at + 120, "D1.D2"); }

  void row(String key, long at, Integer value, long end, String members) {
    advance(key, at);
    input(key, evaluate(condition, reading(key, at, value, ++revision, end, members)));
  }

  void input(String key, InputEvent input) {
    var frame = frames.computeIfAbsent(key, k -> callbacks.empty(
        new BusinessKey(plan.requirements().partition().keyDomain(), new Identity(k))));
    frames.put(key, callbacks.onEvent(frame, new ManagedCallbacks.Observation(500000, null, null),
        operator, input, this::emit));
  }

  Action action(String key) { return frames.get(key).timers().values().iterator().next().action(); }

  void fire(String key, long through, Action action) {
    frames.put(key, callbacks.onTimer(frames.get(key), new ManagedCallbacks.Observation(500000, null, through * 1000),
        (TimerAwareV2) operator, action, this::emit));
  }

  void advance(String key, long through) {
    while (frames.containsKey(key) && !frames.get(key).timers().isEmpty()) {
      var action = action(key);
      if (action.dueMillis() > through * 1000) break;
      fire(key, through, action);
    }
  }
}
