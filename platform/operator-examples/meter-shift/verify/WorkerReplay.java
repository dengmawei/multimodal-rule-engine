package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.ReportIngress;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;

import static io.gewu.examples.metershift.IntervalReportTest.*;
import static io.gewu.examples.metershift.MeterRecords.*;
import static io.gewu.examples.metershift.ReportHost.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅在复测时引入 Worker。用原 ZIP 的规划回执和工厂在真实宿主结班，并在两班间替换宿主。 */
public class WorkerReplay {
  static ManagedTimeHost create(ReportArchiveTest.Loaded loaded) {
    var binding = new Binding(loaded.node(), loaded.factory(), loaded.resources(),
        Map.of("in", IntervalCoverageContract.contract()), ReportIngress::decode,
        action -> RuntimeWindow.Phase.CLOSE_INTERVAL, d -> fail(d.toString()));
    var route = new Route(ReportIngress.ROUTE, Mode.ORDERED, List.of(loaded.node().nodeId()),
        t -> { throw new AssertionError(); });
    return new ManagedTimeHost(PARTITION, new Limits(1, 32, 200000, DAY, 2, 40, 32),
        AVAILABLE, List.of(binding), List.of(route));
  }

  public static void main(String[] args) throws Exception {
    var probe = new ReportArchiveTest();
    probe.temp = Files.createTempDirectory(Path.of("target"), "host-probe");
    try (var loaded = probe.plan(Path.of(args[0]), ProductionCalendar.View.SHIFT);
         var ingress = new ReportIngress(); var before = create(loaded); var after = create(loaded)) {
      io.gewu.platform.plan.ReportClockCheck.check(loaded.node(), loaded.resources());
      var state = before.empty();
      long left = 470 * MINUTE;
      for (var row : List.of(quantity(0, left, "80"), through(left)))
        state = before.apply(state, ingress.accept(row)).state();
      var first = before.apply(state, ingress.cutoff(SHIFT));
      assertEquals(1, first.outputs().size());
      var period = first.outputs().get(0).value().payload();
      assertEquals(new BigDecimal("80.000000"), amount(period, "knownQuantity"));
      assertNull(amount(period, "totalQuantity"));
      assertEquals(SHIFT + 5 * MINUTE, number(period, "cutoff"));
      assertEquals(SHIFT + 6 * MINUTE, millis(first.outputs().get(0).value().eventTime()));
      assertEquals(1, first.state().timers());

      long right = 490 * MINUTE;
      var following = List.of(ingress.accept(quantity(left, right, "20")), ingress.accept(through(right)),
          ingress.accept(quantity(right, 2 * SHIFT, "100")), ingress.accept(through(2 * SHIFT)),
          ingress.cutoff(2 * SHIFT));
      var original = first.state();
      var restored = first.state();
      for (var message : following) {
        var expected = before.apply(original, message);
        var actual = after.apply(restored, message);
        assertEquals(expected, actual);
        original = expected.state();
        restored = actual.state();
        if (message == following.get(4)) {
          assertEquals(2, actual.outputs().size());
          var evidence = actual.outputs().get(0).value().payload();
          assertEquals("UNALLOCATED", string(evidence, "category"));
          assertEquals(new BigDecimal("20.000000"), amount(evidence, "quantity"));
          var second = actual.outputs().get(1).value().payload();
          assertEquals(new BigDecimal("100.000000"), amount(second, "knownQuantity"));
          assertEquals(left, number(second, "coveredMillis"));
          assertEquals(string(evidence, "intervalId"),
              string((PublicValue.ObjectValue) list(second, "gaps").get(0), "intervalId"));
        }
      }
      System.out.println("ManagedTimeHost replay OK " + loaded.node().packageDigest().value()
          + " first=80 second=100 covered=470/480 unallocated=20 pending=" + restored.timers());
    }
  }
}
