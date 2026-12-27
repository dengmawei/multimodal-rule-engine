package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.host.ManagedTimeHost.Mode.ORDERED;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.RuntimeWindow.Policy;
import io.gewu.platform.sdk.ManagedProfile;
import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.host.ManagedTimeHost.Result;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 来源报文和进度为固定样本。实际持久化入口的交接责任，换代后从相同日志重建并从零重演。 */
class ManagedTimeHostIT extends ManagedTimeSamples {
  @Test void replayCommittedIngressAcrossWriterEpochs() throws Exception {
    var route = route(A, A, ORDERED, Policy.STRICT, LEFT);
    var binding = binding(LEFT, ManagedProfile.Clocks.DUAL, true, ManagedTimeHostTest.HOLD);
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var log = kafka.newLog();
      var original = new ArrayList<Result>();
      try (var source = new Source(1, (plan,p) -> kafka.open(log, plan.start(), plan.version(), p), route);
           var host = host(binding, route)) {
        var state = host.empty();
        for (var event : List.of(source.sample(A, 0, 0, 90), source.progress(40000),
            source.sample(A, 55000, 50000, 79), source.progress(90000),
            source.sample(A, 100000, 100000, 90), source.progress(140000),
            source.sample(A, 160000, 160000, 79), source.progress(190000))) {
          var result = host.apply(state, event);
          original.add(result);
          state = result.state();
        }
        assertEquals(1, original.get(2).state().items());
        assertEquals(1, original.get(2).state().timers());
        assertEquals(0, original.get(3).state().timers());
        assertEquals(List.of(160000L, 190000L), original.stream().flatMap(r -> r.outputs().stream())
            .map(e -> e.value().eventTime().instant().toEpochMilli()).toList());
      }

      try (var source = new Source(2, (plan,p) -> kafka.open(log, plan.start(), plan.version(), p), route);
           var host = host(binding, route)) {
        assertEquals(4L, source.run.next().get(0));
        assertEquals(8L, source.journal.head().commitSeq());
        var state = host.empty();
        for (var expected : original) {
          var result = host.apply(state, source.next());
          assertEquals(expected, result);
          state = result.state();
        }
        assertTrue(source.run.input(TARGET, original.size()).isEmpty());
        assertEquals(190000L, state.branches().get(A).closedThrough());
        assertEquals(0, state.timers());
        System.out.printf("replayed=%d digest=%s triggers=%s%n", original.size(),
            source.journal.head().frameDigest().value(),
            original.get(7).outputs().stream().map(e -> e.trigger().value()).toList());
      }
    }
  }
}
