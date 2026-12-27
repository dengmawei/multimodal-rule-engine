package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.sdk.ManagedCallbacks.Observation;
import io.gewu.platform.sdk.ManagedFrame.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import plannerfixture.ManagedPlanner;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 使用 C74 原向量和正式公有值编码，虚拟宿主只驱动单次回调，不模拟写权或外部提交成功。 */
class ManagedCallbacksTest {
  private static final Path VECTORS = Path.of("../contract-json/src/test/resources/runtime");
  private static final Partition PARTITION = new Partition(id("plant-a"), id("replay"), id("v1"),
      id("temperature"), id("p0"));
  private static final BusinessKey KEY = new BusinessKey(id("unit"), id("U01"));
  private static final TextValue A = new TextValue("a"), B = new TextValue("b");
  private static final Int64Value ZERO = new Int64Value(0), ONE = new Int64Value(1);
  private static final Observation START = new Observation(4000, null, null);
  private static final OutputCollector NONE = (port, record) -> fail("unexpected output");
  private static final InputEvent INPUT = new InputEvent("in", new EventRecord(id("reading"),
      new OutputRecord("measurement", new TextValue("U01"), new TimestampValue(4, 0),
          new ObjectValue(Map.of()), Quality.unknown(), new RecordChange.Append()), Map.of()));

  private static Identity id(String value) { return new Identity(value); }

  private static final class Host implements ManagedCallbacks.Host {
    private final PublicValueJsonCodec codec = new PublicValueJsonCodec();

    @Override public long encodedBytes(PublicValue value, ValueType schema) {
      return (schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema)).getBytes(UTF_8).length;
    }

    @Override public RuntimeWindow windowFor(long eventMillis, Identity branch) {
      if (!branch.equals(id("complete"))) throw new IllegalArgumentException("UNKNOWN_BRANCH");
      long start = Math.floorDiv(eventMillis, 10000) * 10000;
      return new RuntimeWindow(2, branch, start, start + 10000, RuntimeWindow.Policy.STRICT,
          RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
    }

    @Override public void diagnose(Diagnostic diagnostic) { fail(); }
  }

  private static class Probe implements Operator {
    final ManagedCallbacks callbacks;
    final OperatorContext context;
    final StateAccess.ValueState count, sum;
    final StateAccess.MapState latest;
    Consumer<OutputCollector> body;

    Probe(String name, String mode) {
      var config = new ConfigurationJsonCodec().canonicalize("{\"mode\":\"" + mode + "\"}");
      var binding = new ResolveContext.Binding(PackageDigest.ofBytes(new byte[]{7}), "test.managed", config.fingerprint());
      var node = new ManagedPlanner().resolve(new ResolveContext(id(name), new Revision("1"), Map.of(), Set.of(), binding),
          new ConfigView(config.value()), new InputContracts(Map.of()));
      callbacks = new ManagedCallbacks(PARTITION, node, node.requiredCapabilities(), Map.of(), new Host());
      context = callbacks.context();
      var descriptors = node.stateDescriptors();
      count = context.state().value(descriptors.get(0));
      sum = context.state().value(descriptors.get(1));
      latest = context.state().map(descriptors.get(2));
    }

    @Override public void open() {}
    @Override public void close() {}
    @Override public void onEvent(InputEvent input, OutputCollector out) { body.accept(out); }

    ManagedFrame event(ManagedFrame frame, Consumer<OutputCollector> run) {
      body = run;
      return callbacks.onEvent(frame, START, this, INPUT, NONE);
    }

    StateAccess.ValueState window(long millis) {
      return sum.inNamespace(ManagedTime.namespace(context.managedTime().windowFor(millis, id("complete"))));
    }
  }

  @Test void identicalNamesDoNotAliasAcrossNodesKeysOrWindows() {
    var left = new Probe("left", "dual");
    var right = new Probe("right", "dual");
    var frames = new HashMap<Owner, ManagedFrame>();
    for (var probe : List.of(left, right)) for (var key : List.of(KEY, new BusinessKey(id("unit"), id("U02")))) {
      var frame = probe.callbacks.empty(key);
      var value = new Int64Value(frames.size());
      frames.put(frame.owner(), probe.event(frame, out -> {
        assertFalse(probe.count.read().present());
        probe.count.update(NullValue.INSTANCE);
        assertSame(NullValue.INSTANCE, probe.count.read().value());
        probe.latest.put(A, value);
        probe.window(9999).update(value);
        assertFalse(probe.window(10000).read().present());
        probe.window(10000).update(ONE);
        assertEquals(value, probe.window(0).read().value());
      }));
    }
    assertEquals(4, frames.size());
    assertThrows(IllegalArgumentException.class, () ->
        right.event(frames.get(left.callbacks.owner(KEY)), out -> fail()));
    assertThrows(IllegalArgumentException.class, () ->
        right.context.state().map(frames.get(left.callbacks.owner(KEY)).states().keySet().stream()
            .map(Cell::descriptor).filter(d -> d.kind() == StateDescriptor.Kind.MAP).findFirst().orElseThrow()));

    for (var entry : frames.entrySet()) {
      var owner = entry.getKey();
      var probe = owner.nodeId().equals(id("left")) ? left : right;
      var expected = new Int64Value((probe == left ? 0 : 2) + (KEY.equals(owner.key()) ? 0 : 1));
      probe.event(entry.getValue(), out -> {
        assertEquals(expected, probe.latest.get(A).value());
        assertEquals(expected, probe.window(1).read().value());
        assertEquals(ONE, probe.window(10000).read().value());
        assertSame(NullValue.INSTANCE, probe.count.read().value());
        probe.count.clear();
        assertFalse(probe.count.read().present());
      });
    }
  }

  @Test void retainedViewsFailOnOtherThreadsExitAndNewCallbackEvenForSameKey() {
    var probe = new Probe("mean", "dual");
    var stale = new ArrayList<Runnable>();
    var next = probe.event(probe.callbacks.empty(KEY), output -> {
      var time = probe.context.managedTime();
      var view = probe.context.current();
      var page = probe.latest.read(0, 1);
      var window = probe.window(10000);
      stale.add(() -> time.cancel(id("start"), EVENT_TIME));
      stale.add(view::processingTime);
      stale.add(page::size);
      stale.add(window::read);
      stale.add(() -> output.emit("out", INPUT.event().value()));
      CompletableFuture.runAsync(() -> {
        stale.forEach(use -> assertThrows(IllegalStateException.class, use::run));
        assertThrows(IllegalStateException.class, probe.latest::clear);
      }).join();
    });
    assertThrows(IllegalStateException.class, probe.count::read);
    assertThrows(IllegalStateException.class, probe.context::managedTime);
    stale.forEach(use -> assertThrows(IllegalStateException.class, use::run));
    probe.event(next, output -> stale.forEach(use -> assertThrows(IllegalStateException.class, use::run)));
  }

  @Test void typedOrderedMapsAndWindowLimitsFailWithoutReplacingPriorFrame() {
    var p = new Probe("mean", "dual");
    var frame = p.event(p.callbacks.empty(KEY), out -> {
      p.latest.put(B, ZERO);
      p.latest.put(A, ONE);
      p.latest.put(B, ONE);
      assertEquals(List.of(new StateAccess.Entry(A, ONE)), p.latest.read(0, 1));
      assertEquals(List.of(new StateAccess.Entry(B, ONE)), p.latest.read(1, 1));
      assertThrows(IllegalArgumentException.class, () -> p.latest.read(-1, 1));
      assertThrows(IllegalArgumentException.class, () -> p.latest.put(ZERO, ONE));
      assertThrows(IllegalStateException.class, () -> p.latest.put(new TextValue("c"), ONE));
      p.latest.remove(A);
      assertFalse(p.latest.get(A).present());
      assertThrows(IllegalStateException.class, () -> p.latest.put(new TextValue("长".repeat(80)), ONE));
      assertThrows(IllegalStateException.class, p.sum::read);
      var forged = new RuntimeWindow(2, id("complete"), 1, 9000, RuntimeWindow.Policy.STRICT,
          RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
      assertThrows(IllegalArgumentException.class, () -> p.sum.inNamespace(ManagedTime.namespace(forged)));
      for (int i = 0; i < 16; i++) p.window(i * 10000).update(ZERO);
      assertThrows(IllegalStateException.class, () -> p.window(160000).update(ONE));
      p.window(0).clear();
      p.window(160000).update(ONE);
    });
    assertThrows(WireException.class, () -> p.event(frame, out -> {
      p.latest.clear();
      p.count.update(A);
    }));
    p.event(frame, out -> {
      assertEquals(ONE, p.latest.get(B).value());
      assertFalse(p.window(0).read().present());
      assertEquals(ONE, p.window(160000).read().value());
    });
  }

  @Test void c74PendingActionsUseIndependentClocksAndOriginalIdentity() throws Exception {
    var commit = new RuntimeJsonCodec().read(Files.readString(VECTORS.resolve("v2/commit.json")), RuntimeCommit.class);
    assertEquals(PARTITION, commit.predecessor().partition());
    var p = new Probe("mean", "dual");
    var timers = new HashMap<Slot,Registration>();
    for (var action : commit.pendingActions())
      timers.put(new Slot(action.slot(), action.domain()), new Registration(action, null));
    var frame = new ManagedFrame(p.callbacks.owner(KEY), Map.of(), timers, 1);
    var clock = new Observation(20000, 10000L, null);
    var event = commit.pendingActions().get(0);
    assertSame(frame, p.callbacks.onTimer(frame, clock, (t, o) -> fail(), event, NONE));

    var after = p.callbacks.onTimer(frame, clock, (t, o) -> {
      assertEquals(RUNTIME_CLOCK, t.action().domain());
      assertEquals(20000, t.observedAtMillis());
      assertEquals(15000, t.action().dueMillis());
      p.count.update(ZERO);
    }, commit.pendingActions().get(1), NONE);
    var next = p.callbacks.onTimer(after, new Observation(20000, 10000L, 20000L), (t, o) -> {
      assertEquals(event, t.action());
      assertEquals(new TimestampValue(10, 0), p.context.current().watermark());
      assertEquals(new TimestampValue(20, 0), p.context.current().targetWatermark());
      assertEquals(ZERO, p.count.read().value());
    }, event, NONE);
    assertTrue(next.timers().isEmpty());
    assertSame(next, p.callbacks.onTimer(next, clock, (t, o) -> fail(), event, NONE));
  }

  @Test void resetCancelRollbackAndExpiryCannotReviveOldGeneration() {
    var p = new Probe("mean", "dual");
    var name = id("snapshot");
    var frame = p.event(p.callbacks.empty(KEY), out -> {
      assertNull(p.context.current().watermark());
      assertThrows(UnsupportedOperationException.class, p.context::timers);
      p.context.managedTime().register(name, EVENT_TIME, 5000, null);
      p.context.managedTime().register(name, RUNTIME_CLOCK, 5000, null);
      p.latest.put(A, ONE);
    });
    var old = frame.timers().get(new Slot(name, RUNTIME_CLOCK)).action();
    var replaced = p.event(frame, out -> {
      for (int i = 0; i < 2; i++) p.context.managedTime().cancel(name, RUNTIME_CLOCK);
      p.context.managedTime().register(name, RUNTIME_CLOCK, 5000, NullValue.INSTANCE);
    });
    var time = new Observation(5000, 3000L, null);
    assertSame(replaced, p.callbacks.onTimer(replaced, time, (t, o) -> fail(), old, NONE));
    var action = replaced.timers().get(new Slot(name, RUNTIME_CLOCK)).action();
    assertTrue(action.generation() > old.generation());
    assertThrows(IllegalStateException.class, () -> p.callbacks.onTimer(replaced, time, (t, o) -> {
      p.latest.clear();
      throw new IllegalStateException("abort");
    }, action, NONE));
    var next = p.callbacks.onTimer(replaced, time, (t, o) -> {
      assertEquals(1, t.occurrence());
      assertSame(NullValue.INSTANCE, t.payload());
      assertEquals(ONE, p.latest.get(A).value());
      p.latest.put(B, ZERO);
    }, action, NONE);
    assertEquals(Set.of(new Slot(name, EVENT_TIME)), next.timers().keySet());
    p.event(next, out -> assertEquals(ZERO, p.latest.get(B).value()));

    var clockOnly = new Probe("clock", "clock");
    assertThrows(UnsupportedOperationException.class, () -> clockOnly.event(clockOnly.callbacks.empty(KEY),
        out -> clockOnly.context.managedTime().register(name, EVENT_TIME, 0, null)));
  }

  @Test void groupedInputAndTimerShareStateAcrossHostRebinding() throws Exception {
    var sampling = new RuntimeJsonCodec().readLegacyEvent(Files.readString(VECTORS.resolve("v1/event-2.json"))).value();
    var group = new SamplingGroup(id("join"), SamplingEventJsonCodec.sampleGroupId(sampling), sampling, List.of(INPUT));
    var key = new BusinessKey(id("unit"), sampling.rule().subjectId());
    var p = new Probe("join", "group");
    var operator = new SamplingGroupOperator() {
      public void open() {}
      public void close() {}
      public void onSamplingGroup(SamplingGroup input, OutputCollector output) {
        assertEquals(input.businessKey(), p.context.current().businessKey());
        p.latest.put(A, ONE);
        p.context.managedTime().register(id("period"), EVENT_TIME, 5000, null);
      }
    };
    var frame = p.callbacks.onSamplingGroup(p.callbacks.empty(key), START, operator, group, NONE);
    assertThrows(IllegalArgumentException.class, () -> p.event(frame, out -> fail()));
    var replacement = new Probe("join", "group");
    var action = frame.timers().values().iterator().next().action();
    var after = replacement.callbacks.onTimer(frame, new Observation(8000, 5000L, null), (t, o) -> {
      assertEquals(ONE, replacement.latest.get(A).value());
      replacement.latest.remove(A);
      replacement.context.managedTime().register(id("period"), EVENT_TIME, 10000, null);
    }, action, NONE);
    assertTrue(after.states().isEmpty());
    assertEquals(2, after.lastGeneration());
  }
}
