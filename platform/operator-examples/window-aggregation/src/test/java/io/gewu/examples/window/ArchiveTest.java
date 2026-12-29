package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.examples.window.Packages.*;
import static io.gewu.examples.window.Replay.*;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveTest {
  @TempDir Path root;

  static ResolvedNode plan(Path root, Material pkg, EventContract input, String policy, String metric,
                           boolean negative) throws Exception {
    var manifest = pkg.manifest();
    boolean group = manifest.packageId().equals("same-window");
    var config = new ConfigurationJsonCodec().canonicalize(manifest.annotations().get("gewu:example")
        .replace("TIMELY", policy).replace("HELD", metric));
    var context = new ResolveContext(id(manifest.packageId()), new Revision("1"), group ? REL : Map.of(), CAPS);
    var request = PlanningWire.Request.discover(id("discover"), pkg.digest(), manifest.operatorType(),
        config, context, null);
    var discovery = pkg.plan(root, request);
    assertEquals("OK", discovery.code(), discovery::toString);
    var bindings = inputs(input == null ? WindowPlan.readings(WindowSpec.read(new ConfigView(config.value()), false)) : input);
    var response = pkg.plan(root, request.resolve(id("resolve"), discovery.ports(), bindings));
    assertEquals("OK", response.code(), response::toString);
    var node = response.resolved();
    assertEquals(pkg.digest(), node.packageDigest());
    assertEquals(Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", policy.equals("TIMELY") ? CLOCK : EVENT),
        node.requiredCapabilities());
    assertEquals(Set.of(EVENT, CLOCK, "PORT_DISCOVERY_V1"), manifest.providedCapabilities());
    assertNull(SamplingChecks.nodeMismatch(manifest, node, CAPS));

    if (negative) {
      var legacy = new ResolveContext(context.nodeId(), context.contextRevision(), context.resources(),
          Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1"));
      var rejected = pkg.plan(root, PlanningWire.Request.discover(id("missing"), pkg.digest(), manifest.operatorType(),
          config, legacy, null).resolve(id("reject"), discovery.ports(), bindings));
      assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
      assertNull(rejected.resolved());
    }
    return node;
  }

  @Test void sourceContractMatchesRealWindow() throws Exception {
    var source = Packages.readings();
    var context = new ResolveContext(id("source"), new Revision("1"), Map.of(), CAPS);
    var request = PlanningWire.Request.discover(id("discover"), source.digest(), source.manifest().operatorType(),
        new ConfigurationJsonCodec().canonicalize("{}"), context, null);
    var discovery = source.plan(root, request);
    assertEquals("OK", discovery.code(), discovery::toString);
    var resolved = source.plan(root, request.resolve(id("resolve"), discovery.ports(), new InputContracts(Map.of())));
    assertEquals("OK", resolved.code(), resolved::toString);
    assertNull(SamplingChecks.nodeMismatch(source.manifest(), resolved.resolved(), CAPS));
    plan(root, archive(false), resolved.resolved().outputContracts().get("out"), "TIMELY", "HELD", false);
  }

  @Test void isolatedArchivesAndRestoredActions() throws Exception {
    var stats = archive(false);
    var association = archive(true);
    var node = plan(root, stats, null, "TIMELY", "HELD", true);
    var group = plan(root, association, node.outputContracts().get("out"), "TIMELY", "HELD", true);
    try (var a = stats.load(root); var b = association.load(root)) {
      assertThrows(ClassNotFoundException.class, () -> a.loadClass(association.manifest().backend().factoryClass()));
      assertThrows(ClassNotFoundException.class, () -> b.loadClass(stats.manifest().backend().factoryClass()));
      var pumps = stats.factory(a);
      var unit = new Replay(group, association.factory(b), REL, "U01");
      for (var key : List.of("P101", "P102")) {
        var h = new Replay(node, pumps, Map.of(), key);
        h.sample("start", 0, key.equals("P101") ? 10 : 40, 15000);
        if (key.equals("P101")) {
          h.sample("t5", 5000, 20, 20000);
          h.sample("t9", 9000, 30, 24000);
        }
        var prior = h.frame;
        h.recover();
        h.advance(10000);
        var completed = h.frame;
        h.frame = prior;
        h.recover();
        h.advance(10000);
        assertEquals(completed, h.frame);
        assertEquals(h.results.get(0), h.results.get(1));
        unit.send(h.results.get(0));
        unit.recover();
        unit.send(h.results.get(1));
        h.operator.close();
      }
      assertEquals(1, unit.results.size());
      assertMean(unit.results.get(0), "28");
      unit.operator.close();
    }
  }
}
